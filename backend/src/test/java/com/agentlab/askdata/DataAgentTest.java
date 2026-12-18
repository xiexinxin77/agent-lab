package com.agentlab.askdata;

import com.agentlab.askdata.agent.AgentEvent;
import com.agentlab.askdata.agent.DataAgent;
import com.agentlab.askdata.llm.LlmClient;
import com.agentlab.askdata.llm.LlmResponse;
import com.agentlab.askdata.llm.LlmStreamListener;
import com.agentlab.askdata.llm.Messages;
import com.agentlab.askdata.llm.ToolCall;
import com.agentlab.askdata.memory.ConversationStore;
import com.agentlab.askdata.memory.LongTermMemory;
import com.agentlab.askdata.memory.MemoryItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 不需要真实大模型：用 Mockito 模拟 LlmClient，按剧本返回“先调工具、再回答”，
 * 验证 Agent 主循环、工具执行、示例库和记忆召回能跑通。
 */
@SpringBootTest
class DataAgentTest {

    @MockBean
    LlmClient llm;

    @Autowired
    DataAgent agent;

    @Autowired
    ConversationStore store;

    @Autowired
    LongTermMemory memory;

    @Autowired
    ObjectMapper mapper;

    @Test
    void toolLoopRunsSqlAndAnswers() throws Exception {
        String sql = "SELECT COUNT(*) AS cnt, SUM(amount) AS gmv FROM orders WHERE status = 'PAID'";
        when(llm.chat(anyList(), any(), any())).thenReturn(
                toolCallResponse("call_1", "describe_table", "{\"tables\":[\"orders\"]}"),
                toolCallResponse("call_2", "run_sql", mapper.writeValueAsString(Collections.singletonMap("sql", sql))),
                answer("已支付订单的 GMV 为 xxx 元。"));

        List<AgentEvent> events = new ArrayList<>();
        agent.chat("s1", "GMV 是多少？", events::add);

        List<String> types = new ArrayList<>();
        events.forEach(e -> types.add(e.getType()));
        assertFalse(types.contains("error"), "events: " + types);
        assertEquals("answer", types.get(types.size() - 2));

        // run_sql 真的在示例库上执行了，并返回了一行数据
        AgentEvent sqlResult = events.stream()
                .filter(e -> "tool_result".equals(e.getType()) && "run_sql".equals(e.getData().get("name")))
                .findFirst().get();
        assertEquals(false, sqlResult.getData().get("error"));
        assertEquals(1, ((Map<?, ?>) sqlResult.getData().get("data")).get("row_count"));

        // 预置的 GMV 口径被自动召回，并拼进了用户消息
        AgentEvent recall = events.stream().filter(e -> "memory_recall".equals(e.getType())).findFirst().get();
        assertFalse(((List<?>) recall.getData().get("items")).isEmpty());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ObjectNode>> captor = ArgumentCaptor.forClass(List.class);
        verify(llm, atLeastOnce()).chat(captor.capture(), any(), any());
        List<ObjectNode> lastRequest = captor.getValue();
        assertTrue(lastRequest.get(1).path("content").asText().contains("<相关记忆>"));
        // system, user, assistant(tool_calls), tool, assistant(tool_calls), tool
        assertEquals(6, lastRequest.size());
        assertEquals("tool", lastRequest.get(5).path("role").asText());

        // 这一轮完整写入了短期记忆
        assertEquals(1, store.get("s1").turnCount());
        assertEquals(Collections.singletonList(sql), store.get("s1").getTurns().get(0).getSqls());
    }

    @Test
    void sqlErrorsGoBackToTheModel() {
        when(llm.chat(anyList(), any(), any())).thenReturn(
                toolCallResponse("c1", "run_sql", "{\"sql\":\"SELECT no_such_col FROM orders\"}"),
                toolCallResponse("c2", "run_sql", "{\"sql\":\"DELETE FROM orders\"}"),
                answer("抱歉"));
        List<AgentEvent> events = new ArrayList<>();
        agent.chat("s2", "test", events::add);
        long errors = events.stream()
                .filter(e -> "tool_result".equals(e.getType()) && Boolean.TRUE.equals(e.getData().get("error")))
                .count();
        assertEquals(2, errors);
    }

    @Test
    void recallFindsGlossary() {
        List<MemoryItem> hits = memory.search("上个月各品类的毛利率是多少", 3);
        assertFalse(hits.isEmpty());
        assertTrue(hits.get(0).getContent().contains("毛利"));
    }

    @Test
    void saveMemoryToolPersistsAndIsRecalled() {
        when(llm.chat(anyList(), any(), any())).thenReturn(
                toolCallResponse("m1", "save_memory",
                        "{\"category\":\"glossary\",\"content\":\"复购客户指 30 天内下单 2 次及以上的客户\",\"keywords\":\"复购,复购率\"}"),
                answer("好的，记住了"));
        List<AgentEvent> events = new ArrayList<>();
        agent.chat("s3", "以后复购按 30 天内下单两次算", events::add);
        AgentEvent saved = events.stream()
                .filter(e -> "tool_result".equals(e.getType()) && "save_memory".equals(e.getData().get("name")))
                .findFirst().get();
        assertEquals(false, saved.getData().get("error"), String.valueOf(saved.getData()));
        assertTrue(memory.search("上个月复购率多少", 3).get(0).getContent().contains("复购"));
    }

    @Test
    void streamedDeltasAreForwardedAsEvents() {
        when(llm.chat(anyList(), any(), any())).thenAnswer(inv -> {
            LlmStreamListener l = inv.getArgument(2);
            l.onReasoningDelta("先想");
            l.onReasoningDelta("一想");
            l.onContentDelta("你好");
            l.onContentDelta("！");
            return answer("你好！");
        });
        List<AgentEvent> events = new ArrayList<>();
        agent.chat("s4", "hi", events::add);

        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        for (AgentEvent e : events) {
            if ("content_delta".equals(e.getType())) content.append(e.getData().get("delta"));
            if ("reasoning_delta".equals(e.getType())) reasoning.append(e.getData().get("delta"));
        }
        assertEquals("你好！", content.toString());
        assertEquals("先想一想", reasoning.toString());
        AgentEvent first = events.stream().filter(e -> "content_delta".equals(e.getType())).findFirst().get();
        assertEquals(1, first.getData().get("step"));
        // 流式片段之后仍然有完整的 answer 事件
        assertEquals("answer", events.get(events.size() - 2).getType());
    }

    private LlmResponse toolCallResponse(String id, String name, String args) {
        ObjectNode msg = Messages.assistant(null);
        ArrayNode calls = msg.putArray("tool_calls");
        ObjectNode c = calls.addObject();
        c.put("id", id);
        c.put("type", "function");
        c.putObject("function").put("name", name).put("arguments", args);
        return new LlmResponse(msg, null, null,
                Collections.singletonList(new ToolCall(id, name, args)), "tool_calls", 10, 5);
    }

    private LlmResponse answer(String text) {
        return new LlmResponse(Messages.assistant(text), text, null, Collections.emptyList(), "stop", 10, 5);
    }
}
