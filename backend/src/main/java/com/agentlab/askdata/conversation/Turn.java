package com.agentlab.askdata.conversation;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 一轮对话：用户提问 → (模型调工具 → 工具结果)* → 模型最终回答 */
public class Turn {
    private final String question;
    private final List<ObjectNode> messages = new ArrayList<>();
    private List<Map<String, Object>> events = new ArrayList<>();
    private final List<String> sqls = new ArrayList<>();
    private String answer;
    private int seq;
    private int promptTokens;
    private int completionTokens;
    private Timestamp createdAt;

    public Turn(String question) {
        this.question = question;
    }

    public void add(ObjectNode message) { messages.add(message); }

    public void addSql(String sql) { sqls.add(sql); }

    public String getQuestion() { return question; }
    public List<ObjectNode> getMessages() { return messages; }
    public List<String> getSqls() { return sqls; }
    public void setSqls(String sql) { this.sqls.add(sql); }
    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }
    public void setMessages(List<ObjectNode> messages) {
        this.messages.addAll(messages);
    }
    public List<Map<String, Object>> getEvents() { return events; }
    public void setEvents(List<Map<String, Object>> events) { this.events = events; }
    public int getSeq() { return seq; }
    public void setSeq(int seq) { this.seq = seq; }
    public int getPromptTokens() { return promptTokens; }
    public void setPromptTokens(int promptTokens) { this.promptTokens = promptTokens; }
    public int getCompletionTokens() { return completionTokens; }
    public void setCompletionTokens(int completionTokens) { this.completionTokens = completionTokens; }
    public Timestamp getCreatedAt() { return createdAt; }
    public void setCreatedAt(Timestamp createdAt) { this.createdAt = createdAt; }
}
