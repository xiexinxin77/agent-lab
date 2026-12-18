package com.agentlab.askdata.llm;

import com.agentlab.askdata.config.AskDataProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.sse.EventSource;
import okhttp3.sse.EventSourceListener;
import okhttp3.sse.EventSources;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 手写的 OpenAI 兼容协议客户端（POST {baseUrl}/v1/chat/completions），HTTP 用 OkHttp。
 * 没用任何大模型 SDK，就是为了让你看清 function calling 和流式输出在 HTTP 层面长什么样。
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
 *
 * <h3>流式输出的整条链路（两段 SSE）</h3>
 * <pre>
 *  大模型 ──SSE──▶ 本类（OkHttp EventSource）──回调──▶ DataAgent ──AgentEvent──▶ AgentEventStream(SseEmitter) ──SSE──▶ 浏览器
 *          ①                    onEvent(data)        onContentDelta                           ②
 * </pre>
 * ① 我们是客户端：OkHttp 读大模型的 SSE，每收到一条 "data: {...}" 就回调一次 onEvent；
 * ② 我们是服务端：AgentEventStream 用 SseEmitter 把事件再推给浏览器，事件的格式全部定义在 AgentEvent 里。
 */
@Component
public class OpenAiCompatibleClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleClient.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final AskDataProperties.Llm cfg;
    private final ObjectMapper mapper;
    /** OkHttpClient 自带连接池和线程池，全局一个就够 */
    private final OkHttpClient http;

    public OpenAiCompatibleClient(AskDataProperties props, ObjectMapper mapper) {
        this.cfg = props.getLlm();
        this.mapper = mapper;
        this.http = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                // 流式下 readTimeout 是"两个数据包之间最多等多久"，不是整个回答的总时长
                .readTimeout(cfg.getTimeoutSeconds(), TimeUnit.SECONDS)
                .build();
    }

    // ------------------------------------------------------------------ 非流式

    @Override
    public LlmResponse chat(List<ObjectNode> messages, ArrayNode tools) {
        ObjectNode body = buildBody(messages, tools);
        log.debug("LLM request: {}", body);
        try (Response resp = http.newCall(buildRequest(body)).execute()) {
            String text = bodyString(resp);
            if (!resp.isSuccessful()) {
                throw new LlmException("LLM 接口返回 " + resp.code() + "：" + text);
            }
            log.debug("LLM response: {}", text);
            return LlmResponses.parse(mapper, mapper.readTree(text));
        } catch (IOException e) {
            throw new LlmException("调用 LLM 失败：" + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ 流式

    /**
     * 流式调用：请求体加 "stream": true，响应变成 SSE（每条 "data: {...}"，最后 "data: [DONE]"）。
     *
     * OkHttp 的 EventSource 是异步的：请求在 OkHttp 自己的线程里跑，数据通过 EventSourceListener 回调进来。
     * 但 Agent 主循环需要拿到完整结果（tool_calls 要等参数拼齐才能执行），
     * 所以这里用一个 CompletableFuture 把"异步回调"变回"同步返回"：
     * <pre>
     *   onEvent   → 交给 StreamAccumulator 拼接，同时把文字片段回调给 listener（前端的打字机效果就来自这里）
     *   [DONE]/onClosed → future.complete(完整结果)
     *   onFailure → future.completeExceptionally(异常)
     *   当前线程  → future.get() 等结果
     * </pre>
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

        Request request = buildRequest(body).newBuilder()
                .header("Accept", "text/event-stream")   // 显式声明要 SSE
                .build();

        StreamAccumulator acc = new StreamAccumulator(mapper, listener);
        CompletableFuture<LlmResponse> future = new CompletableFuture<>();

        EventSourceListener sseListener = new EventSourceListener() {
            @Override
            public void onOpen(EventSource es, Response response) {
                log.debug("LLM stream opened: HTTP {}", response.code());
            }

            /** 每条 SSE 事件回调一次；data 已经去掉了 "data:" 前缀 */
            @Override
            public void onEvent(EventSource es, String id, String type, String data) {
                if (future.isDone()) {
                    return;
                }
                try {
                    if (acc.accept(data)) {          // 收到 [DONE]
                        future.complete(acc.finish());
                        es.cancel();                 // 主动断开，不等服务端关连接
                    }
                } catch (Exception e) {
                    future.completeExceptionally(e);
                    es.cancel();
                }
            }

            /** 服务端正常关闭了连接（有的接口不发 [DONE]，直接断开） */
            @Override
            public void onClosed(EventSource es) {
                log.debug("LLM stream closed");
                future.complete(acc.finish());       // 已经 complete 过的话这句是空操作
            }

            /** 连不上 / HTTP 非 2xx / 返回的不是 SSE / 中途断网，都走这里 */
            @Override
            public void onFailure(EventSource es, Throwable t, Response response) {
                if (future.isDone()) {
                    return;                          // 收到 [DONE] 后我们自己 cancel 引起的，忽略
                }
                // 有的接口会忽略 stream 参数，直接返回完整 JSON（200 + application/json）。
                // OkHttp 发现 content-type 不是 text/event-stream 就会走到这里，当成非流式结果解析即可
                if (response != null && response.isSuccessful() && isJson(response)) {
                    try {
                        future.complete(LlmResponses.parse(mapper, mapper.readTree(bodyString(response))));
                    } catch (Exception e) {
                        future.completeExceptionally(e);
                    }
                    return;
                }
                future.completeExceptionally(toLlmException(t, response));
            }
        };

        EventSource eventSource = EventSources.createFactory(http).newEventSource(request, sseListener);
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("流式调用被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof LlmException) {
                throw (LlmException) cause;
            }
            throw new LlmException("调用 LLM 失败：" + cause.getMessage(), cause);
        } finally {
            eventSource.cancel();                    // 无论成功失败都确保连接被释放
        }
    }

    /** 把 onFailure 的几种情况翻译成可读的错误 */
    private static LlmException toLlmException(Throwable t, Response response) {
        // 情况 A：服务端有响应，但 HTTP 状态码不是 2xx（401 Key 不对、429 限流、500 服务异常……）
        if (response != null && !response.isSuccessful()) {
            return new LlmException("LLM 接口返回 " + response.code() + "：" + bodyString(response));
        }
        // 情况 B：网络层异常（连接被拒、超时、连接重置、返回的 content-type 不对……）
        if (t != null) {
            return new LlmException("调用 LLM 失败：" + t.getMessage(), t);
        }
        return new LlmException("LLM 流式请求异常中断");
    }

    // ------------------------------------------------------------------ 工具方法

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

    private Request buildRequest(ObjectNode body) {
        String json;
        try {
            json = mapper.writeValueAsString(body);
        } catch (IOException e) {
            throw new LlmException("序列化请求失败：" + e.getMessage(), e);
        }
        return new Request.Builder()
                .url(url())
                .header("Authorization", "Bearer " + cfg.getApiKey())
                .post(RequestBody.create(json, JSON))
                .build();
    }

    private static boolean isJson(Response response) {
        ResponseBody b = response.body();
        MediaType type = b == null ? null : b.contentType();
        return type != null && "json".equalsIgnoreCase(type.subtype());
    }

    /** 响应体只能读一次 */
    private static String bodyString(Response response) {
        try {
            ResponseBody b = response.body();
            return b == null ? "" : b.string();
        } catch (IOException e) {
            return "（读取响应体失败：" + e.getMessage() + "）";
        }
    }

    private String url() {
        String base = cfg.getBaseUrl();
        return (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + cfg.getChatPath();
    }
}
