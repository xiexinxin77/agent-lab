package com.agentlab.askdata.memory;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/** 一轮对话：用户提问 → (模型调工具 → 工具结果)* → 模型最终回答 */
public class Turn {
    private final String question;
    private final List<ObjectNode> messages = new ArrayList<>();
    private final List<String> sqls = new ArrayList<>();
    private String answer;

    public Turn(String question) {
        this.question = question;
    }

    public void add(ObjectNode message) { messages.add(message); }

    public void addSql(String sql) { sqls.add(sql); }

    public String getQuestion() { return question; }
    public List<ObjectNode> getMessages() { return messages; }
    public List<String> getSqls() { return sqls; }
    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }
}
