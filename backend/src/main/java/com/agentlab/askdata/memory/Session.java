package com.agentlab.askdata.memory;

import com.agentlab.askdata.llm.Messages;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个会话的短期记忆 = 早期对话的摘要 + 最近几轮对话原文。
 *
 * 发给模型的 messages 由三段拼成：
 *   [system 提示词]  [system: 早期对话摘要(可选)]  [最近几轮 Turn 的全部消息]  [当前 Turn]
 *
 * 按“轮”(Turn) 来存而不是按消息存，是为了截断时不会把 assistant 的 tool_calls
 * 和对应的 tool 结果拆开——拆开了接口会直接报错。
 */
public class Session {

    private final String id;
    private final List<Turn> turns = new ArrayList<>();
    private String summary;

    public Session(String id) {
        this.id = id;
    }

    public synchronized List<ObjectNode> buildMessages(String systemPrompt, Turn current) {
        List<ObjectNode> out = new ArrayList<>();
        out.add(Messages.system(systemPrompt));
        if (summary != null) {
            out.add(Messages.system("以下是本会话较早对话的摘要，供你理解上下文：\n" + summary));
        }
        for (Turn t : turns) {
            out.addAll(t.getMessages());
        }
        if (current != null) {
            out.addAll(current.getMessages());
        }
        return out;
    }

    public synchronized void addTurn(Turn t) { turns.add(t); }

    public synchronized int turnCount() { return turns.size(); }

    /** 取出最早的 n 轮（用于压缩），并从短期记忆里移除 */
    public synchronized List<Turn> popOldest(int n) {
        List<Turn> old = new ArrayList<>(turns.subList(0, Math.min(n, turns.size())));
        turns.subList(0, old.size()).clear();
        return old;
    }

    public synchronized List<Turn> getTurns() { return new ArrayList<>(turns); }

    public String getId() { return id; }
    public synchronized String getSummary() { return summary; }
    public synchronized void setSummary(String summary) { this.summary = summary; }
}
