package com.agentlab.askdata.web;

import com.agentlab.askdata.llm.LlmClient;
import com.agentlab.askdata.llm.LlmResponse;
import com.agentlab.askdata.llm.LlmStreamListener;
import com.agentlab.askdata.llm.Messages;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

/** 从浏览器的视角看 /api/chat：收到的是一串 "data: {...}" 事件，顺序和内容符合 AgentEvent 定义的协议。 */
@SpringBootTest
@AutoConfigureMockMvc
class ChatStreamTest {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper mapper;
    @MockBean
    private LlmClient llm;

    @Test
    void streamsAgentEventsAsSse() throws Exception {
        when(llm.chat(anyList(), any(), any())).thenAnswer(inv -> {
            LlmStreamListener l = inv.getArgument(2);
            l.onContentDelta("你");
            l.onContentDelta("好");
            return new LlmResponse(Messages.assistant("你好"), "你好", null, Collections.emptyList(), "stop", 3, 2);
        });

        List<JsonNode> events = postChat("{\"sessionId\":\"sse-test\",\"message\":\"hi\"}");

        List<String> types = new ArrayList<>();
        events.forEach(e -> types.add(e.path("type").asText()));
        assertEquals(Arrays.asList("memory_recall", "step", "content_delta", "content_delta", "answer", "done"), types);
        assertEquals("你", events.get(2).path("delta").asText());
        assertEquals("你好", events.get(4).path("content").asText());
        assertEquals(1, events.get(5).path("steps").asInt());
    }

    @Test
    void invalidRequestGetsSingleErrorEvent() throws Exception {
        List<JsonNode> events = postChat("{\"sessionId\":\"x\",\"message\":\"  \"}");
        assertEquals(1, events.size());
        assertEquals("error", events.get(0).path("type").asText());
    }

    private List<JsonNode> postChat(String body) throws Exception {
        MvcResult started = mvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(body))
                .andExpect(request().asyncStarted())
                .andReturn();
        String sse = mvc.perform(asyncDispatch(started)).andReturn().getResponse().getContentAsString(
                StandardCharsets.UTF_8);

        List<JsonNode> events = new ArrayList<>();
        for (String line : sse.split("\n")) {
            if (line.startsWith("data:")) {
                events.add(mapper.readTree(line.substring(5)));
            }
        }
        return events;
    }
}
