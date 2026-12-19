package com.agentlab.askdata.web.dto;

import lombok.Data;

import java.sql.Timestamp;

@Data
public class SessionSummaryDTO {
    private String id;
    private String title;
    private Timestamp updatedAt;
}
