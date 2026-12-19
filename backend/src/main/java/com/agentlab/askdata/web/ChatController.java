package com.agentlab.askdata.web;

import com.agentlab.askdata.agent.AgentEvent;
import com.agentlab.askdata.agent.DataAgent;
import com.agentlab.askdata.web.dto.ChatRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 对话接口：POST /api/chat，返回 SSE 流（text/event-stream），
 * Agent 每走一步就推一条事件，前端实时展示“思考链路”。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    /** 一次提问最长处理多久，超时后推一条 error 并断开 */
    private static final long TIMEOUT_MILLIS = 60 * 60 * 1000L;

    private final DataAgent agent;
    private final ExecutorService executor = Executors.newFixedThreadPool(8);

    public ChatController(DataAgent agent) {
        this.agent = agent;
    }

    /**
     * 返回值 SseEmitter 让 Spring 保持连接；真正的活在后台线程里跑，
     * Agent 产生的每个事件经 {@link AgentEventStream} 推给前端。
     */
    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody ChatRequest req) {
        AgentEventStream stream = new AgentEventStream(TIMEOUT_MILLIS);
        if (req.getSessionId() == null || req.getMessage() == null || req.getMessage().trim().isEmpty()) {
            stream.onEvent(AgentEvent.error("sessionId 和 message 不能为空"));
            stream.complete();
            return stream.getEmitter();
        }
        executor.submit(() -> {
            try {
                agent.chat(req.getSessionId(), req.getMessage().trim(), stream);
            } finally {
                stream.complete();
            }
        });
        return stream.getEmitter();
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
