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
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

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

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(cfg.getApiKey());

        String url = trimEnd(cfg.getBaseUrl()) + cfg.getChatPath();
        log.debug("LLM request: {}", body);
        JsonNode resp;
        try {
            resp = http.postForObject(url, new HttpEntity<>(body, headers), JsonNode.class);
        } catch (HttpStatusCodeException e) {
            throw new LlmException("LLM 接口返回 " + e.getRawStatusCode() + "：" + e.getResponseBodyAsString(), e);
        } catch (Exception e) {
            throw new LlmException("调用 LLM 失败：" + e.getMessage(), e);
        }
        log.debug("LLM response: {}", resp);
        return parse(resp);
    }

    private LlmResponse parse(JsonNode resp) {
        if (resp == null || !resp.path("choices").isArray() || resp.path("choices").size() == 0) {
            throw new LlmException("LLM 返回格式不对：" + resp);
        }
        JsonNode choice = resp.path("choices").get(0);
        JsonNode message = choice.path("message");

        String content = textOrNull(message.get("content"));
        String reasoning = textOrNull(message.get("reasoning_content"));

        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode tc : message.path("tool_calls")) {
            JsonNode fn = tc.path("function");
            calls.add(new ToolCall(tc.path("id").asText(), fn.path("name").asText(), fn.path("arguments").asText("{}")));
        }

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
            assistant.set("tool_calls", message.get("tool_calls"));
        }

        JsonNode usage = resp.path("usage");
        return new LlmResponse(assistant, content, reasoning, calls,
                choice.path("finish_reason").asText(""),
                usage.path("prompt_tokens").asInt(0), usage.path("completion_tokens").asInt(0));
    }

    private static String textOrNull(JsonNode n) {
        return (n == null || n.isNull()) ? null : n.asText();
    }

    private static String trimEnd(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
