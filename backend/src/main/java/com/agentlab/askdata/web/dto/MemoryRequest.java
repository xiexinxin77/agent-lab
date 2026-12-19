package com.agentlab.askdata.web.dto;

import lombok.Data;

@Data
public class MemoryRequest {
    private String category;
    private String content;
    private String keywords;
}
