package com.agentlab.askdata.llm;

import com.agentlab.askdata.config.AskDataProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 手写的 OpenAI 兼容协议客户端（POST {baseUrl}/v1/chat/completions）。
 * 没用任何 SDK，就是为了让你看清 function calling 在 HTTP 层面长什么样。
 *
 * 请求体：
 * <pre>
 * {
 *   "model": "deepseek-chat",
 *   "messages": [ {"role":"system","content":"..."}, {"role":"user","content":"..."} ],
 *   "tools": [ {"type":"function","function":{"name":"run_sql","description":"...","parameters":{JSON Schema}}} ]
 * }
 * </pre>
 * 模型想调用工具时，返回 finish_reason = "tool_calls"，message.tool_calls 里是要调的函数和参数。
 * 加上 "stream": true 后，响应变成 SSE 流，见 {@link #chat(List, ArrayNode, LlmStreamListener)}。
 */
@Component
public class OpenAiCompatibleClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleClient.class);

    private final AskDataProperties.Llm cfg;
    private final ObjectMapper mapper;
    private final RestTemplate http;

    public OpenAiCompatibleClient(AskDataProperties props, ObjectMapper mapper, RestTemplateBuilder builder) {
        this.cfg = props.getLlm();
        this.mapper = mapper;
        this.http = builder
                .setConnectTimeout(Duration.ofSeconds(10))
                .setReadTimeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                .build();
    }

    @Override
    public LlmResponse chat(List<ObjectNode> messages, ArrayNode tools) {
        ObjectNode body = buildBody(messages, tools);
        log.debug("LLM request: {}", body);
        JsonNode resp;
        try {
            resp = http.postForObject(url(), new HttpEntity<>(body, headers()), JsonNode.class);
        } catch (HttpStatusCodeException e) {
            throw new LlmException("LLM 接口返回 " + e.getRawStatusCode() + "：" + e.getResponseBodyAsString(), e);
        } catch (Exception e) {
            throw new LlmException("调用 LLM 失败：" + e.getMessage(), e);
        }
        log.debug("LLM response: {}", resp);
        return parse(resp);
    }

    /**
     * 流式调用：请求体加 "stream": true，响应变成 SSE，每行 "data: {...}"，最后一行 "data: [DONE]"。
     * 每个 chunk 的 choices[0].delta 里是增量：content / reasoning_content 是文字片段，直接推出去；
     * tool_calls 也是分片到达的——第一片带 id 和 name，后面每片带一小段 arguments，按 index 拼接。
     */
    @Override
    public LlmResponse chat(List<ObjectNode> messages, ArrayNode tools, LlmStreamListener listener) {
        if (!cfg.isStream() || listener == null) {
            return chat(messages, tools);
        }
        ObjectNode body = buildBody(messages, tools);
        body.put("stream", true);
        body.putObject("stream_options").put("include_usage", true);   // 让最后一个 chunk 带上 token 用量
        log.debug("LLM stream request: {}", body);

        HttpHeaders headers = headers();
        headers.setAccept(Arrays.asList(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON));
        byte[] payload;
        try {
            payload = mapper.writeValueAsBytes(body);
        } catch (IOException e) {
            throw new LlmException("序列化请求失败：" + e.getMessage(), e);
        }
        try {
            return http.execute(url(), HttpMethod.POST,
                    req -> {
                        req.getHeaders().putAll(headers);
                        req.getBody().write(payload);
                    },
                    resp -> {
                        MediaType type = resp.getHeaders().getContentType();
                        if (type != null && MediaType.APPLICATION_JSON.isCompatibleWith(type)) {
                            // 有的接口会忽略 stream 参数，直接返回完整 JSON
                            return parse(mapper.readTree(resp.getBody()));
                        }
                        return readStream(resp.getBody(), listener);
                    });
        } catch (HttpStatusCodeException e) {
            throw new LlmException("LLM 接口返回 " + e.getRawStatusCode() + "：" + e.getResponseBodyAsString(), e);
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            throw new LlmException("调用 LLM 失败：" + e.getMessage(), e);
        }
    }

    LlmResponse readStream(InputStream in, LlmStreamListener listener) throws IOException {
        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        Map<Integer, ToolCallBuilder> calls = new TreeMap<>();
        String finishReason = "";
        int promptTokens = 0;
        int completionTokens = 0;
        int lastIndex = 0;

        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.startsWith("data:")) {
                continue;   // 空行、": keep-alive" 注释行等
            }
            String data = line.substring(5).trim();
            if (data.isEmpty()) {
                continue;
            }
            if ("[DONE]".equals(data)) {
                break;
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
                continue;   // 只带 usage 的最后一个 chunk
            }
            JsonNode choice = choices.get(0);
            JsonNode delta = choice.path("delta");

            String r = textOrNull(delta.get("reasoning_content"));
            if (r != null && !r.isEmpty()) {
                reasoning.append(r);
                listener.onReasoningDelta(r);
            }
            String c = textOrNull(delta.get("content"));
            if (c != null && !c.isEmpty()) {
                content.append(c);
                listener.onContentDelta(c);
            }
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
                String name = textOrNull(fn.get("name"));
                if (name != null && !name.isEmpty()) b.name = name;
                String args = textOrNull(fn.get("arguments"));
                if (args != null) b.arguments.append(args);
            }
            String fr = textOrNull(choice.get("finish_reason"));
            if (fr != null && !fr.isEmpty()) {
                finishReason = fr;
            }
        }

        List<ToolCall> toolCalls = new ArrayList<>();
        for (ToolCallBuilder b : calls.values()) {
            String args = b.arguments.length() == 0 ? "{}" : b.arguments.toString();
            toolCalls.add(new ToolCall(b.id, b.name, args));
        }
        LlmResponse result = build(content.length() == 0 ? null : content.toString(),
                reasoning.length() == 0 ? null : reasoning.toString(),
                toolCalls, finishReason, promptTokens, completionTokens);
        log.debug("LLM stream response: {}", result.getAssistantMessage());
        return result;
    }

    private static class ToolCallBuilder {
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();
    }

    private ObjectNode buildBody(List<ObjectNode> messages, ArrayNode tools) {
        if (cfg.getApiKey() == null || cfg.getApiKey().trim().isEmpty()) {
            throw new LlmException("没有配置 API Key：请设置环境变量 LLM_API_KEY（以及按需设置 LLM_BASE_URL / LLM_MODEL）");
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("model", cfg.getModel());
        body.put("temperature", cfg.getTemperature());
        ArrayNode msgs = body.putArray("messages");
        messages.forEach(msgs::add);
        if (tools != null && tools.size() > 0) {
            body.set("tools", tools);
            body.put("tool_choice", "auto");
        }
        return body;
    }

    private HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(cfg.getApiKey());
        return headers;
    }

    private String url() {
        return trimEnd(cfg.getBaseUrl()) + cfg.getChatPath();
    }

    private LlmResponse parse(JsonNode resp) {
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
        return build(textOrNull(message.get("content")), textOrNull(message.get("reasoning_content")), calls,
                choice.path("finish_reason").asText(""),
                usage.path("prompt_tokens").asInt(0), usage.path("completion_tokens").asInt(0));
    }

    private LlmResponse build(String content, String reasoning, List<ToolCall> calls, String finishReason,
                              int promptTokens, int completionTokens) {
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

    private static String textOrNull(JsonNode n) {
        return (n == null || n.isNull()) ? null : n.asText();
    }

    private static String trimEnd(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
