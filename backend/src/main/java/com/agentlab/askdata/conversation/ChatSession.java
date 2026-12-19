package com.agentlab.askdata.conversation;

import lombok.Data;

import java.sql.Timestamp;

@Data
public class ChatSession {
    private String id;
    private String userId;
    private String title;
    private String summary;
    private int compactedSeq;
    private int turnCount;
    private Timestamp createdAt;
    private Timestamp updatedAt;
}
