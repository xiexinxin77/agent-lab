package com.agentlab.askdata.web.dto;

import com.agentlab.askdata.conversation.Turn;
import lombok.Data;

import java.util.List;

@Data
public class SessionDetailDTO {
    private String id;
    private String title;
    private String summary;
    private List<Turn> turns;
}
