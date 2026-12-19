package com.agentlab.askdata.conversation;

import lombok.Data;

import java.sql.Timestamp;

@Data
public class ChatTurn {
    private String sessionId;
    private int seq;
    private String question;
    private String answer;
    private String messagesJson;
    private String sqlsJson;
    private String eventsJson;
    private int promptTokens;
    private int completionTokens;
    private Timestamp createdAt;
}
