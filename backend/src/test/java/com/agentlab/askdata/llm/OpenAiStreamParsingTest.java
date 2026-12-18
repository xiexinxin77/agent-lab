package com.agentlab.askdata.llm;

import com.agentlab.askdata.config.AskDataProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 解析 stream: true 返回的 SSE：文字片段实时回调，tool_calls 分片按 index 拼接。 */
class OpenAiStreamParsingTest {

    private final OpenAiCompatibleClient client =
            new OpenAiCompatibleClient(new AskDataProperties(), new ObjectMapper(), new RestTemplateBuilder());

    @Test
    void contentAndReasoningDeltas() throws Exception {
        String sse = ""
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"想\"}}]}\n\n"
                + ": keep-alive\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"GMV \"}}]}\n\n"
                + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"是 100 元\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":7}}\n\n"
                + "data: [DONE]\n\n";
        List<String> content = new ArrayList<>();
        List<String> reasoning = new ArrayList<>();
        LlmResponse r = client.readStream(in(sse), new LlmStreamListener() {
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
    }

    @Test
    void toolCallFragmentsAreJoined() throws Exception {
        String sse = ""
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_a\",\"type\":\"function\",\"function\":{\"name\":\"run_sql\",\"arguments\":\"\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"sql\\\":\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"SELECT 1\\\"}\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"call_b\",\"function\":{\"name\":\"list_tables\",\"arguments\":\"\"}}]}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";
        LlmResponse r = client.readStream(in(sse), new LlmStreamListener() {});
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

    private static ByteArrayInputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }
}
