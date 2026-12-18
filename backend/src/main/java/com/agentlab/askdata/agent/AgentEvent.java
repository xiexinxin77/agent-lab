package com.agentlab.askdata.agent;

import com.agentlab.askdata.llm.ToolCall;
import com.agentlab.askdata.memory.MemoryItem;
import com.agentlab.askdata.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 推给前端的事件 —— 这个文件就是"后端 → 前端"的完整协议。
 *
 * 每个事件最终变成一条 SSE：{@code data: {"type":"tool_call","id":"...","name":"run_sql",...}}，
 * 前端按 type 分发（见 frontend/src/App.vue 的 applyEvent 和 components/AgentTrace.vue）。
 *
 * 一次提问的典型顺序：
 * <pre>
 *   compaction?  memory_recall
 *   step(1)  reasoning_delta* content_delta*  reasoning?  text?  (tool_call tool_result)*
 *   step(2)  ...
 *   step(N)  reasoning_delta* content_delta*  reasoning?  answer  done
 *   出错时任意位置：error
 * </pre>
 * 想加一种新事件：在这里加一个工厂方法，再到前端加一个分支，就够了。
 */
public class AgentEvent {

    private final String type;
    private final Map<String, Object> data = new LinkedHashMap<>();

    private AgentEvent(String type) {
        this.type = type;
    }

    // ------------------------------------------------------------ 记忆

    /** 短期记忆太长，前 turns 轮被压缩成了 summary */
    public static AgentEvent compaction(int turns, String summary) {
        return new AgentEvent("compaction").with("turns", turns).with("summary", summary);
    }

    /** 按问题召回的长期记忆 */
    public static AgentEvent memoryRecall(List<MemoryItem> items) {
        return new AgentEvent("memory_recall").with("items", items);
    }

    // ------------------------------------------------------------ 每一步调用模型

    /** 开始第 step 次调用模型 */
    public static AgentEvent step(int step) {
        return new AgentEvent("step").with("step", step);
    }

    /** 流式：思考过程片段（推理模型才有） */
    public static AgentEvent reasoningDelta(int step, String delta) {
        return new AgentEvent("reasoning_delta").with("step", step).with("delta", delta);
    }

    /**
     * 流式：正文片段。此时还不知道它是最终回答还是"调用工具前说的话"，
     * 要等这一步结束后的 {@link #text} 或 {@link #answer} 来定性。
     */
    public static AgentEvent contentDelta(int step, String delta) {
        return new AgentEvent("content_delta").with("step", step).with("delta", delta);
    }

    /** 这一步完整的思考过程（流式时前端用它校正拼接结果） */
    public static AgentEvent reasoning(int step, String content) {
        return new AgentEvent("reasoning").with("step", step).with("content", content);
    }

    /** 模型在调用工具之前说的话（说明之前的 content_delta 不是最终回答） */
    public static AgentEvent text(int step, String content) {
        return new AgentEvent("text").with("step", step).with("content", content);
    }

    // ------------------------------------------------------------ 工具

    /** 模型请求调用工具 */
    public static AgentEvent toolCall(ToolCall call, JsonNode arguments) {
        return new AgentEvent("tool_call")
                .with("id", call.getId()).with("name", call.getName()).with("arguments", arguments);
    }

    /** 工具执行结果。data 是给界面看的（表格、图表），出错时 content 是错误信息 */
    public static AgentEvent toolResult(ToolCall call, ToolResult result) {
        return new AgentEvent("tool_result")
                .with("id", call.getId()).with("name", call.getName())
                .with("error", result.isError())
                .with("content", result.isError() ? result.getForModel() : null)
                .with("data", result.getForUi());
    }

    // ------------------------------------------------------------ 结束

    /** 最终回答 */
    public static AgentEvent answer(String content) {
        return new AgentEvent("answer").with("content", content);
    }

    /** 本次提问结束，附带统计 */
    public static AgentEvent done(int steps, int promptTokens, int completionTokens, int sessionTurns) {
        return new AgentEvent("done")
                .with("steps", steps)
                .with("prompt_tokens", promptTokens)
                .with("completion_tokens", completionTokens)
                .with("session_turns", sessionTurns);
    }

    /** 出错 */
    public static AgentEvent error(String message) {
        return new AgentEvent("error").with("message", message);
    }

    // ------------------------------------------------------------

    private AgentEvent with(String key, Object value) {
        data.put(key, value);
        return this;
    }

    public String getType() { return type; }

    public Map<String, Object> getData() { return Collections.unmodifiableMap(data); }

    /** 序列化成发给前端的 JSON 对象：{"type": ..., 其余字段平铺} */
    public Map<String, Object> toPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.putAll(data);
        return payload;
    }
}
