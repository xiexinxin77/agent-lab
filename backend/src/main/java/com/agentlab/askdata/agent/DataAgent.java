package com.agentlab.askdata.agent;

import com.agentlab.askdata.config.AskDataProperties;
import com.agentlab.askdata.llm.LlmClient;
import com.agentlab.askdata.llm.LlmResponse;
import com.agentlab.askdata.llm.LlmStreamListener;
import com.agentlab.askdata.llm.Messages;
import com.agentlab.askdata.llm.ToolCall;
import com.agentlab.askdata.memory.ConversationStore;
import com.agentlab.askdata.memory.LongTermMemory;
import com.agentlab.askdata.memory.MemoryItem;
import com.agentlab.askdata.memory.Session;
import com.agentlab.askdata.memory.Turn;
import com.agentlab.askdata.sql.SchemaService;
import com.agentlab.askdata.tool.ToolRegistry;
import com.agentlab.askdata.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;

/**
 * ★ 整个项目的核心：Agent 主循环（ReAct / function calling loop）。
 *
 * <pre>
 *   用户提问
 *     │  ① 召回长期记忆，拼进用户消息
 *     ▼
 *   ┌──────────────────────────────┐
 *   │ ② 调用模型（带上 tools 定义）    │◄─────────┐
 *   └──────────────────────────────┘          │
 *     │                                         │
 *     ├─ finish_reason = tool_calls ──► ③ 执行工具，结果作为 role=tool 消息追加
 *     │
 *     └─ 普通回答 ──► ④ 输出答案，本轮存入短期记忆
 * </pre>
 *
 * 模型本身不会执行任何东西，它只是“说”要调用哪个函数、参数是什么；
 * 真正执行的是我们的代码。这就是 function calling 的本质。
 */
@Service
public class DataAgent {

    private static final Logger log = LoggerFactory.getLogger(DataAgent.class);

    private final LlmClient llm;
    private final ToolRegistry tools;
    private final ConversationStore conversations;
    private final LongTermMemory longTermMemory;
    private final ContextCompactor compactor;
    private final ObjectMapper mapper;
    private final AskDataProperties.Agent cfg;
    private final SchemaService schema;
    private volatile String systemPrompt;

    public DataAgent(LlmClient llm, ToolRegistry tools, ConversationStore conversations,
                     LongTermMemory longTermMemory, ContextCompactor compactor, ObjectMapper mapper,
                     AskDataProperties props, SchemaService schema) {
        this.llm = llm;
        this.tools = tools;
        this.conversations = conversations;
        this.longTermMemory = longTermMemory;
        this.compactor = compactor;
        this.mapper = mapper;
        this.cfg = props.getAgent();
        this.schema = schema;
    }

    public void chat(String sessionId, String question, AgentListener listener) {
        Session session = conversations.getOrCreate(sessionId);
        // 同一会话串行处理，避免两个请求同时改写历史
        synchronized (session) {
            try {
                doChat(session, question, listener);
            } catch (Exception e) {
                log.warn("agent failed", e);
                listener.onEvent(AgentEvent.of("error").with("message", e.getMessage()));
            }
        }
    }

    private void doChat(Session session, String question, AgentListener listener) {
        // —— 短期记忆：太长就压缩 ——
        int compacted = compactor.compactIfNeeded(session);
        if (compacted > 0) {
            listener.onEvent(AgentEvent.of("compaction")
                    .with("turns", compacted).with("summary", session.getSummary()));
        }

        // —— ① 长期记忆：按问题召回相关条目 ——
        List<MemoryItem> recalled = longTermMemory.recall(question, cfg.getRecallLimit());
        listener.onEvent(AgentEvent.of("memory_recall").with("items", recalled));

        Turn turn = new Turn(question);
        turn.add(Messages.user(buildUserMessage(question, recalled)));

        ArrayNode toolSchemas = tools.schemas();
        int promptTokens = 0;
        int completionTokens = 0;

        for (int step = 1; step <= cfg.getMaxSteps(); step++) {
            listener.onEvent(AgentEvent.of("step").with("step", step));

            // —— ② 调用模型 ——
            LlmResponse resp = llm.chat(session.buildMessages(systemPrompt(), turn), toolSchemas,
                    forwardDeltas(step, listener));
            promptTokens += resp.getPromptTokens();
            completionTokens += resp.getCompletionTokens();
            turn.add(resp.getAssistantMessage());

            if (notBlank(resp.getReasoningContent())) {
                listener.onEvent(AgentEvent.of("reasoning").with("step", step).with("content", resp.getReasoningContent()));
            }

            if (!resp.hasToolCalls()) {
                // —— ④ 没有工具调用 = 模型给出了最终回答 ——
                finish(session, turn, resp.getContent(), promptTokens, completionTokens, step, listener);
                return;
            }

            if (notBlank(resp.getContent())) {
                listener.onEvent(AgentEvent.of("text").with("step", step).with("content", resp.getContent()));
            }

            // —— ③ 执行模型要求的每一个工具调用（一次可能有多个），结果逐条追加 ——
            for (ToolCall call : resp.getToolCalls()) {
                JsonNode args = parseQuietly(call.getArguments());
                listener.onEvent(AgentEvent.of("tool_call")
                        .with("id", call.getId()).with("name", call.getName()).with("arguments", args));

                ToolResult result = tools.execute(call);
                if (("run_sql".equals(call.getName()) || "render_chart".equals(call.getName())) && !result.isError()) {
                    turn.addSql(args.path("sql").asText());
                }
                turn.add(Messages.tool(call.getId(), result.getForModel()));

                listener.onEvent(AgentEvent.of("tool_result")
                        .with("id", call.getId()).with("name", call.getName())
                        .with("error", result.isError())
                        .with("content", result.isError() ? result.getForModel() : null)
                        .with("data", result.getForUi()));
            }
        }

        // —— 超过最大步数：不再给工具，让模型基于已有信息作答，防止无限循环 ——
        turn.add(Messages.user("（系统提示：已达到最大工具调用次数。请不要再调用工具，基于已有信息直接回答；信息不足就说明还缺什么。）"));
        LlmResponse last = llm.chat(session.buildMessages(systemPrompt(), turn), null,
                forwardDeltas(cfg.getMaxSteps() + 1, listener));
        turn.add(last.getAssistantMessage());
        finish(session, turn, last.getContent(),
                promptTokens + last.getPromptTokens(), completionTokens + last.getCompletionTokens(),
                cfg.getMaxSteps() + 1, listener);
    }

    private void finish(Session session, Turn turn, String answer, int promptTokens, int completionTokens,
                        int steps, AgentListener listener) {
        turn.setAnswer(answer);
        session.addTurn(turn);   // 只有完整结束的一轮才写入短期记忆，失败的轮次直接丢弃，历史始终合法
        listener.onEvent(AgentEvent.of("answer").with("content", answer));
        listener.onEvent(AgentEvent.of("done")
                .with("steps", steps)
                .with("prompt_tokens", promptTokens)
                .with("completion_tokens", completionTokens)
                .with("session_turns", session.turnCount()));
    }

    /**
     * 流式调用时把模型吐出的文字片段实时转成事件推给前端：
     *   reasoning_delta  思考过程片段
     *   content_delta    正文片段——此时还不知道是最终回答还是“调用工具前说的话”，
     *                    流结束后会再发一个完整的 text（有工具调用）或 answer（最终回答）事件来定性。
     */
    private LlmStreamListener forwardDeltas(int step, AgentListener listener) {
        return new LlmStreamListener() {
            @Override
            public void onReasoningDelta(String delta) {
                listener.onEvent(AgentEvent.of("reasoning_delta").with("step", step).with("delta", delta));
            }

            @Override
            public void onContentDelta(String delta) {
                listener.onEvent(AgentEvent.of("content_delta").with("step", step).with("delta", delta));
            }
        };
    }

    /** 召回的记忆和当前日期放在用户消息里（而不是系统提示词里），保持系统提示词稳定 */
    private String buildUserMessage(String question, List<MemoryItem> recalled) {
        StringBuilder sb = new StringBuilder();
        if (!recalled.isEmpty()) {
            sb.append("<相关记忆>\n");
            for (MemoryItem m : recalled) {
                sb.append("- [").append(m.getCategory()).append("] ").append(m.getContent()).append('\n');
            }
            sb.append("</相关记忆>\n");
        }
        sb.append("<当前日期>").append(LocalDate.now()).append("</当前日期>\n\n");
        sb.append(question);
        return sb.toString();
    }

    private String systemPrompt() {
        if (systemPrompt == null) {
            systemPrompt = Prompts.system(schema.dialect(), schema.getDialect().getHints());
        }
        return systemPrompt;
    }

    private JsonNode parseQuietly(String json) {
        try {
            return mapper.readTree(json == null || json.isEmpty() ? "{}" : json);
        } catch (Exception e) {
            return mapper.getNodeFactory().textNode(json);
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
