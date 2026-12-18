package com.agentlab.askdata.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 把流式返回的一个个 chunk 拼成完整结果。只管"拼"，不管网络——网络那一层交给 OkHttp。
 *
 * 每次 OkHttp 收到一条 SSE 事件，就把它的 data（已经去掉了 "data:" 前缀）交给 {@link #accept(String)}：
 * <pre>
 * {"choices":[{"delta":{"content":"GMV "}}]}                         → 文字片段，回调 onContentDelta，并累加
 * {"choices":[{"delta":{"reasoning_content":"想"}}]}                  → 思考片段，回调 onReasoningDelta，并累加
 * {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"sq"}}]}}]}
 *                                                                     → 工具调用参数的一小段，按 index 拼接，不回调
 * {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":7}}  → 最后一个 chunk 带 token 用量
 * [DONE]                                                              → 结束标记
 * </pre>
 * 流结束后调 {@link #finish()} 拿到和非流式调用一样的 {@link LlmResponse}。
 */
class StreamAccumulator {

    private final ObjectMapper mapper;
    private final LlmStreamListener listener;

    private final StringBuilder content = new StringBuilder();
    private final StringBuilder reasoning = new StringBuilder();
    private final Map<Integer, ToolCallBuilder> calls = new TreeMap<>();
    private String finishReason = "";
    private int promptTokens;
    private int completionTokens;
    private int lastIndex;
    private boolean done;

    StreamAccumulator(ObjectMapper mapper, LlmStreamListener listener) {
        this.mapper = mapper;
        this.listener = listener;
    }

    /**
     * 处理一条 SSE 事件的 data。
     * @return 收到 [DONE] 时返回 true
     */
    boolean accept(String data) throws IOException {
        if (data == null || data.trim().isEmpty()) {
            return done;
        }
        data = data.trim();
        if ("[DONE]".equals(data)) {
            done = true;
            return true;
        }
        JsonNode chunk = mapper.readTree(data);
        if (chunk.has("error")) {
            throw new LlmException("LLM 流式返回错误：" + chunk.get("error"));
        }

        JsonNode usage = chunk.path("usage");
        if (usage.isObject()) {
            promptTokens = usage.path("prompt_tokens").asInt(promptTokens);
            completionTokens = usage.path("completion_tokens").asInt(completionTokens);
        }
        JsonNode choices = chunk.path("choices");
        if (!choices.isArray() || choices.size() == 0) {
            return false;   // 只带 usage 的最后一个 chunk
        }
        JsonNode choice = choices.get(0);
        JsonNode delta = choice.path("delta");

        // 1. 思考过程片段：边收边推
        String r = text(delta.get("reasoning_content"));
        if (r != null && !r.isEmpty()) {
            reasoning.append(r);
            listener.onReasoningDelta(r);
        }
        // 2. 正文片段：边收边推
        String c = text(delta.get("content"));
        if (c != null && !c.isEmpty()) {
            content.append(c);
            listener.onContentDelta(c);
        }
        // 3. 工具调用：第一片带 id 和 name，后面每片带一小段 arguments，按 index 拼起来
        for (JsonNode tc : delta.path("tool_calls")) {
            String id = tc.path("id").asText("");
            int index;
            if (tc.has("index")) {
                index = tc.path("index").asInt();
            } else if (!id.isEmpty() && calls.containsKey(lastIndex) && !id.equals(calls.get(lastIndex).id)) {
                index = calls.size();   // 少数接口不带 index：出现新的 id 就当作下一个调用
            } else {
                index = lastIndex;
            }
            lastIndex = index;
            ToolCallBuilder b = calls.computeIfAbsent(index, k -> new ToolCallBuilder());
            if (!id.isEmpty()) b.id = id;
            JsonNode fn = tc.path("function");
            String name = text(fn.get("name"));
            if (name != null && !name.isEmpty()) b.name = name;
            String args = text(fn.get("arguments"));
            if (args != null) b.arguments.append(args);
        }
        // 4. 结束原因：stop = 正常说完；tool_calls = 要调工具
        String fr = text(choice.get("finish_reason"));
        if (fr != null && !fr.isEmpty()) {
            finishReason = fr;
        }
        return false;
    }

    /** 流结束：把累加的内容组装成完整结果 */
    LlmResponse finish() {
        List<ToolCall> toolCalls = new ArrayList<>();
        for (ToolCallBuilder b : calls.values()) {
            String args = b.arguments.length() == 0 ? "{}" : b.arguments.toString();
            toolCalls.add(new ToolCall(b.id, b.name, args));
        }
        return LlmResponses.build(mapper,
                content.length() == 0 ? null : content.toString(),
                reasoning.length() == 0 ? null : reasoning.toString(),
                toolCalls, finishReason, promptTokens, completionTokens);
    }

    private static String text(JsonNode n) {
        return (n == null || n.isNull()) ? null : n.asText();
    }

    private static class ToolCallBuilder {
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
    }
}
