package com.agentlab.askdata.conversation;

import com.agentlab.askdata.web.dto.SessionDetailDTO;
import com.agentlab.askdata.web.dto.SessionSummaryDTO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 会话持久化服务：统一管理会话上下文读写、摘要更新与历史查询。 */
@Service
public class ConversationService {

    private static final TypeReference<List<ObjectNode>> MESSAGES = new TypeReference<List<ObjectNode>>() {};
    private static final TypeReference<List<Map<String, Object>>> EVENTS = new TypeReference<List<Map<String, Object>>>() {};

    private final ChatSessionMapper sessionMapper;
    private final ChatTurnMapper turnMapper;
    private final ObjectMapper json;

    public ConversationService(ChatSessionMapper sessionMapper, ChatTurnMapper turnMapper, ObjectMapper json) {
        this.sessionMapper = sessionMapper;
        this.turnMapper = turnMapper;
        this.json = json;
    }

    public List<SessionSummaryDTO> getSessions(String userId) {
        List<ChatSession> chatSessions = sessionMapper.selectList(userId);
        return chatSessions.stream()
                .map(this::toSummaryDTO)
                .collect(Collectors.toList());
    }

    public SessionDetailDTO getSessionDetails(String sessionId) {
        ChatSession chatSession = sessionMapper.selectById(sessionId);
        SessionDetailDTO dto = new SessionDetailDTO();
        dto.setId(chatSession.getId());
        dto.setTitle(chatSession.getTitle());
        dto.setSummary(chatSession.getSummary());
        dto.setTurns(turnMapper.selectAfter(sessionId, 0).stream()
                .map(this::toDomain)
                .collect(Collectors.toList()));
        return dto;
    }

    public void insertNewSession(String sessionId, String question) {
        ChatSession chatSession = sessionMapper.selectById(sessionId);
        if (chatSession == null) {
            chatSession = new ChatSession();
            chatSession.setId(sessionId);
            chatSession.setTitle(question);
            sessionMapper.insert(chatSession);
        }
    }

    public SessionContext load(String sessionId) {
        ChatSession chatSession = sessionMapper.selectById(sessionId);
        List<ChatTurn> active = turnMapper.selectAfter(sessionId, chatSession.getCompactedSeq());
        List<Turn> activeTurns = active.stream()
                .map(this::toDomain)
                .collect(Collectors.toList());
        return new SessionContext(sessionId, chatSession.getSummary(), chatSession.getCompactedSeq(),
                chatSession.getTurnCount(), activeTurns);
    }

    public void appendTurn(SessionContext context, Turn turn) {
        turn.setSeq(context.nextSeq());
        turnMapper.insert(toEntity(context.getSessionId(), turn));
        sessionMapper.finishTurn(context.getSessionId());
    }

    public void updateSummary(String sessionId, String summary, int compactedSeq) {
        sessionMapper.updateSummary(sessionId, summary, compactedSeq);
    }

    // ------------------------------------------------------------------ 对象转换

    private ChatTurn toEntity(String sessionId, Turn turn) {
        ChatTurn chatTurn = new ChatTurn();
        chatTurn.setSessionId(sessionId);
        chatTurn.setSeq(turn.getSeq());
        chatTurn.setQuestion(turn.getQuestion());
        chatTurn.setAnswer(turn.getAnswer());
        chatTurn.setMessagesJson(write(turn.getMessages()));
        chatTurn.setSqlsJson(write(turn.getSqls()));
        chatTurn.setEventsJson(write(turn.getEvents()));
        chatTurn.setPromptTokens(turn.getPromptTokens());
        chatTurn.setCompletionTokens(turn.getCompletionTokens());
        return chatTurn;
    }

    private Turn toDomain(ChatTurn chatTurn) {
        Turn turn = new Turn(chatTurn.getQuestion());
        turn.setSeq(chatTurn.getSeq());
        turn.setAnswer(chatTurn.getAnswer());
        turn.setPromptTokens(chatTurn.getPromptTokens());
        turn.setCompletionTokens(chatTurn.getCompletionTokens());
        turn.setCreatedAt(chatTurn.getCreatedAt());
        turn.setSqls(chatTurn.getSqlsJson());
        turn.setEvents(read(chatTurn.getEventsJson(), EVENTS));
        turn.setMessages(read(chatTurn.getMessagesJson(), MESSAGES));
        return turn;
    }

    private SessionSummaryDTO toSummaryDTO(ChatSession chatSession) {
        SessionSummaryDTO dto = new SessionSummaryDTO();
        dto.setId(chatSession.getId());
        dto.setTitle(chatSession.getTitle());
        dto.setUpdatedAt(chatSession.getUpdatedAt());
        return dto;
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("JSON 序列化失败", ex);
        }
    }

    private <T> T read(String text, TypeReference<T> type) {
        try {
            return json.readValue(text, type);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("JSON 反序列化失败", ex);
        }
    }
}
