package com.agentlab.askdata.llm;

import com.agentlab.askdata.config.AskDataProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 起一个假的 LLM 服务（MockWebServer），让 OkHttp 真的走一遍 SSE 收发：
 * 文字片段实时回调，tool_calls 分片按 index 拼接，出错时给出可读的异常。
 */
class OpenAiStreamParsingTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private MockWebServer server;
    private OpenAiCompatibleClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        AskDataProperties props = new AskDataProperties();
        props.getLlm().setBaseUrl(server.url("/").toString());
        props.getLlm().setApiKey("test-key");
        props.getLlm().setTimeoutSeconds(5);
        client = new OpenAiCompatibleClient(props, mapper);
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    void contentAndReasoningDeltas() throws Exception {
        server.enqueue(sse(""
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"想\"}}]}\n\n"
                + ": keep-alive\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"GMV \"}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"是 100 元\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":7}}\n\n"
                + "data: [DONE]\n\n"));
        List<String> content = new ArrayList<>();
        List<String> reasoning = new ArrayList<>();
        LlmResponse r = client.chat(userMessage(), null, new LlmStreamListener() {
            @Override public void onReasoningDelta(String d) { reasoning.add(d); }
            @Override public void onContentDelta(String d) { content.add(d); }
        });
        assertEquals(2, content.size());
        assertEquals(1, reasoning.size());
        assertEquals("GMV 是 100 元", r.getContent());
        assertEquals("想", r.getReasoningContent());
        assertEquals("stop", r.getFinishReason());
        assertEquals(12, r.getPromptTokens());
        assertEquals(7, r.getCompletionTokens());
        assertEquals(false, r.hasToolCalls());
        assertNull(r.getAssistantMessage().get("reasoning_content"));

        RecordedRequest req = server.takeRequest();
        assertEquals("/v1/chat/completions", req.getPath());
        assertEquals("Bearer test-key", req.getHeader("Authorization"));
        assertEquals("text/event-stream", req.getHeader("Accept"));
        assertTrue(mapper.readTree(req.getBody().readUtf8()).path("stream").asBoolean());
    }

    @Test
    void toolCallFragmentsAreJoined() {
        server.enqueue(sse(""
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_a\",\"type\":\"function\",\"function\":{\"name\":\"run_sql\",\"arguments\":\"\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"sql\\\":\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"SELECT 1\\\"}\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"call_b\",\"function\":{\"name\":\"list_tables\",\"arguments\":\"\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n"));
        LlmResponse r = client.chat(userMessage(), null, new LlmStreamListener() {});
        assertEquals(2, r.getToolCalls().size());
        assertEquals("call_a", r.getToolCalls().get(0).getId());
        assertEquals("run_sql", r.getToolCalls().get(0).getName());
        assertEquals("{\"sql\":\"SELECT 1\"}", r.getToolCalls().get(0).getArguments());
        assertEquals("list_tables", r.getToolCalls().get(1).getName());
        assertEquals("{}", r.getToolCalls().get(1).getArguments());
        assertEquals("tool_calls", r.getFinishReason());
        assertNull(r.getContent());
        // 拼好的 tool_calls 写回 assistant 消息，下一轮请求要带上
        assertEquals("call_a", r.getAssistantMessage().path("tool_calls").get(0).path("id").asText());
        assertEquals(true, r.getAssistantMessage().get("content").isNull());
    }

    @Test
    void streamWithoutDoneEndsWhenServerCloses() {
        server.enqueue(sse("data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\n"));
        LlmResponse r = client.chat(userMessage(), null, new LlmStreamListener() {});
        assertEquals("hi", r.getContent());
    }

    @Test
    void httpErrorBecomesReadableException() {
        server.enqueue(new MockResponse().setResponseCode(401)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"error\":{\"message\":\"invalid api key\"}}"));
        LlmException e = assertThrows(LlmException.class,
                () -> client.chat(userMessage(), null, new LlmStreamListener() {}));
        assertTrue(e.getMessage().contains("401"), e.getMessage());
        assertTrue(e.getMessage().contains("invalid api key"), e.getMessage());
    }

    @Test
    void errorChunkInsideStreamIsReported() {
        server.enqueue(sse("data: {\"error\":{\"message\":\"rate limited\"}}\n\n"));
        LlmException e = assertThrows(LlmException.class,
                () -> client.chat(userMessage(), null, new LlmStreamListener() {}));
        assertTrue(e.getMessage().contains("rate limited"), e.getMessage());
    }

    @Test
    void plainJsonResponseIsAcceptedWhenServerIgnoresStream() {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}"));
        LlmResponse r = client.chat(userMessage(), null, new LlmStreamListener() {});
        assertEquals("ok", r.getContent());
    }

    private static MockResponse sse(String body) {
        return new MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body);
    }

    private List<ObjectNode> userMessage() {
        return Collections.singletonList(mapper.createObjectNode().put("role", "user").put("content", "GMV 多少"));
    }
}
