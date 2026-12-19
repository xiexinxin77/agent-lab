package com.agentlab.askdata.conversation;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface ChatSessionMapper {
    ChatSession selectById(@Param("id") String id);

    List<ChatSession> selectList(@Param("userId") String userId);

    int insert(ChatSession session);

    int finishTurn(@Param("id") String id);

    int updateSummary(@Param("id") String id, @Param("summary") String summary,
                      @Param("compactedSeq") int compactedSeq);
}
