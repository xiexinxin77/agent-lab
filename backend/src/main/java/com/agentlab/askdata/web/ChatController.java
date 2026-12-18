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

    /** 一次提问最长处理多久，超时后推一条 error 并断开 */
    private static final long TIMEOUT_MILLIS = 5 * 60 * 1000L;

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

    /**
     * 返回值 SseEmitter 让 Spring 保持连接；真正的活在后台线程里跑，
     * Agent 产生的每个事件经 {@link AgentEventStream} 推给前端。
     */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody ChatRequest req) {
        AgentEventStream stream = new AgentEventStream(TIMEOUT_MILLIS);
        if (req.sessionId == null || req.message == null || req.message.trim().isEmpty()) {
            stream.onEvent(AgentEvent.error("sessionId 和 message 不能为空"));
            stream.complete();
            return stream.getEmitter();
        }
        executor.submit(() -> {
            try {
                agent.chat(req.sessionId, req.message.trim(), stream);
            } finally {
                stream.complete();
            }
        });
        return stream.getEmitter();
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

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
