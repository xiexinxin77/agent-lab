package com.agentlab.askdata.memory;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 短期记忆（会话上下文）的存放处。这里放在内存里，重启就没了；
 * 生产环境可以换成 Redis / 数据库，Session 里都是可以序列化的 JSON。
 */
@Component
public class ConversationStore {

    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<>();

    public Session getOrCreate(String sessionId) {
        return sessions.computeIfAbsent(sessionId, Session::new);
    }

    public Session get(String sessionId) {
        return sessions.get(sessionId);
    }

    public void remove(String sessionId) {
        sessions.remove(sessionId);
    }
}
