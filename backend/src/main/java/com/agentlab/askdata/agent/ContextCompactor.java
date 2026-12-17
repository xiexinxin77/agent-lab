package com.agentlab.askdata.agent;

import com.agentlab.askdata.config.AskDataProperties;
import com.agentlab.askdata.llm.LlmClient;
import com.agentlab.askdata.llm.Messages;
import com.agentlab.askdata.memory.Session;
import com.agentlab.askdata.memory.Turn;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 短期记忆压缩：对话太长会超出上下文窗口、也会越来越贵。
 * 策略：保留最近 keepRecentTurns 轮原文，更早的轮次让模型总结成一段摘要（与旧摘要合并）。
 */
@Component
public class ContextCompactor {

    private final LlmClient llm;
    private final AskDataProperties.Agent cfg;

    public ContextCompactor(LlmClient llm, AskDataProperties props) {
        this.llm = llm;
        this.cfg = props.getAgent();
    }

    /** @return 压缩掉的轮数，0 表示没压缩 */
    public int compactIfNeeded(Session session) {
        if (session.turnCount() < cfg.getMaxTurnsBeforeCompact()) {
            return 0;
        }
        int n = session.turnCount() - cfg.getKeepRecentTurns();
        List<Turn> old = session.popOldest(n);

        StringBuilder transcript = new StringBuilder();
        if (session.getSummary() != null) {
            transcript.append("【更早的摘要】\n").append(session.getSummary()).append("\n\n");
        }
        for (Turn t : old) {
            transcript.append("用户：").append(t.getQuestion()).append('\n');
            for (String sql : t.getSqls()) {
                transcript.append("（执行 SQL：").append(sql).append("）\n");
            }
            transcript.append("助手：").append(t.getAnswer()).append("\n\n");
        }

        List<ObjectNode> msgs = new ArrayList<>();
        msgs.add(Messages.system(Prompts.COMPACT_SYSTEM));
        msgs.add(Messages.user(transcript.toString()));
        session.setSummary(llm.chat(msgs, null).getContent());
        return old.size();
    }
}
