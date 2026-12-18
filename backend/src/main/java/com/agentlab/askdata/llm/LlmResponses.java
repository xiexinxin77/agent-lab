package com.agentlab.askdata.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/** 流式和非流式共用：把模型的输出组装成 {@link LlmResponse}。 */
final class LlmResponses {

    private LlmResponses() {}

    /** 解析非流式（一次性）返回的完整 JSON */
    static LlmResponse parse(ObjectMapper mapper, JsonNode resp) {
        if (resp == null || !resp.path("choices").isArray() || resp.path("choices").size() == 0) {
            throw new LlmException("LLM 返回格式不对：" + resp);
        }
        JsonNode choice = resp.path("choices").get(0);
        JsonNode message = choice.path("message");

        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode tc : message.path("tool_calls")) {
            JsonNode fn = tc.path("function");
            calls.add(new ToolCall(tc.path("id").asText(), fn.path("name").asText(), fn.path("arguments").asText("{}")));
        }
        JsonNode usage = resp.path("usage");
        return build(mapper, text(message.get("content")), text(message.get("reasoning_content")), calls,
                choice.path("finish_reason").asText(""),
                usage.path("prompt_tokens").asInt(0), usage.path("completion_tokens").asInt(0));
    }

    static LlmResponse build(ObjectMapper mapper, String content, String reasoning, List<ToolCall> calls,
                             String finishReason, int promptTokens, int completionTokens) {
        // 追加回历史的 assistant 消息：只保留协议需要的字段。
        // reasoning_content 不回传（DeepSeek 文档要求多轮对话时去掉它）。
        ObjectNode assistant = mapper.createObjectNode();
        assistant.put("role", "assistant");
        if (content != null) {
            assistant.put("content", content);
        } else {
            assistant.putNull("content");
        }
        if (!calls.isEmpty()) {
            ArrayNode arr = assistant.putArray("tool_calls");
            for (ToolCall c : calls) {
                ObjectNode n = arr.addObject();
                n.put("id", c.getId());
                n.put("type", "function");
                n.putObject("function").put("name", c.getName()).put("arguments", c.getArguments());
            }
        }
        return new LlmResponse(assistant, content, reasoning, calls, finishReason, promptTokens, completionTokens);
    }

    private static String text(JsonNode n) {
        return (n == null || n.isNull()) ? null : n.asText();
    }
}
