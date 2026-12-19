package com.agentlab.askdata.conversation;

import com.agentlab.askdata.llm.Messages;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

public class SessionContext {
    private final String sessionId;
    private final String summary;
    private final int compactedSeq;
    private final int turnCount;
    private final List<Turn> activeTurns;

    public SessionContext(String sessionId, String summary, int compactedSeq, int turnCount, List<Turn> activeTurns) {
        this.sessionId = sessionId;
        this.summary = summary;
        this.compactedSeq = compactedSeq;
        this.turnCount = turnCount;
        this.activeTurns = activeTurns;
    }

    public List<ObjectNode> buildMessages(String systemPrompt, Turn currentTurn) {
        List<ObjectNode> out = new ArrayList<>();
        if (summary != null && !summary.trim().isEmpty()) {
            out.add(Messages.system(systemPrompt + "\n\n## 以下是本会话较早对话的摘要，供你理解上下文\n" + summary));
        } else {
            out.add(Messages.system(systemPrompt));
        }
        for (Turn turn : activeTurns) {
            out.addAll(turn.getMessages());
        }
        if (currentTurn != null) {
            out.addAll(currentTurn.getMessages());
        }
        return out;
    }

    public int nextSeq() { return turnCount + 1; }

    public String getSessionId() { return sessionId; }
    public String getSummary() { return summary; }
    public int getCompactedSeq() { return compactedSeq; }
    public int getTurnCount() { return turnCount; }
    public List<Turn> getActiveTurns() { return activeTurns; }
}
