package com.agentlab.askdata.web;

import com.agentlab.askdata.conversation.ConversationService;
import com.agentlab.askdata.web.dto.SessionDetailDTO;
import com.agentlab.askdata.web.dto.SessionSummaryDTO;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/sessions")
public class SessionController {
    private final ConversationService conversationService;

    public SessionController(ConversationService conversationService) {
        this.conversationService = conversationService;
    }

    @GetMapping
    public List<SessionSummaryDTO> list() {
        return conversationService.getSessions(null);
    }

    @GetMapping("/{id}")
    public ResponseEntity<SessionDetailDTO> detail(@PathVariable String id) {
        SessionDetailDTO d = conversationService.getSessionDetails(id);
        return d == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(d);
    }
}
