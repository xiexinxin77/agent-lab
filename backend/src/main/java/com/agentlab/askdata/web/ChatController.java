package com.agentlab.askdata.web;

import com.agentlab.askdata.agent.AgentEvent;
import com.agentlab.askdata.agent.DataAgent;
import com.agentlab.askdata.memory.ConversationStore;
import com.agentlab.askdata.memory.Session;
import com.agentlab.askdata.memory.Turn;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 对话接口：POST /api/chat，返回 SSE 流（text/event-stream），
 * Agent 每走一步就推一条事件，前端实时展示“思考链路”。
 */
@RestController
@RequestMapping("/api")
public class ChatController {

    private final DataAgent agent;
    private final ConversationStore conversations;
    private final ExecutorService executor = Executors.newFixedThreadPool(8);

    public ChatController(DataAgent agent, ConversationStore conversations) {
        this.agent = agent;
        this.conversations = conversations;
    }

    public static class ChatRequest {
        public String sessionId;
        public String message;
    }

    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody ChatRequest req) {
        SseEmitter emitter = new SseEmitter(5 * 60 * 1000L);
        if (req.sessionId == null || req.message == null || req.message.trim().isEmpty()) {
            send(emitter, AgentEvent.of("error").with("message", "sessionId 和 message 不能为空"));
            emitter.complete();
            return emitter;
        }
        executor.submit(() -> {
            agent.chat(req.sessionId, req.message.trim(), event -> send(emitter, event));
            emitter.complete();
        });
        return emitter;
    }

    /** 查看某个会话的短期记忆（调试/学习用） */
    @GetMapping("/sessions/{id}")
    public Map<String, Object> session(@PathVariable String id) {
        Session s = conversations.get(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        if (s == null) {
            out.put("turns", new ArrayList<>());
            return out;
        }
        out.put("summary", s.getSummary());
        List<Map<String, Object>> turns = new ArrayList<>();
        for (Turn t : s.getTurns()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("question", t.getQuestion());
            m.put("answer", t.getAnswer());
            m.put("sqls", t.getSqls());
            m.put("messages", t.getMessages());   // 原始协议消息，便于观察 function calling
            turns.add(m);
        }
        out.put("turns", turns);
        return out;
    }

    @DeleteMapping("/sessions/{id}")
    public void clearSession(@PathVariable String id) {
        conversations.remove(id);
    }

    private static void send(SseEmitter emitter, AgentEvent event) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("type", event.getType());
            payload.putAll(event.getData());
            emitter.send(SseEmitter.event().data(payload, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException ignored) {
            // 客户端断开了，忽略
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
