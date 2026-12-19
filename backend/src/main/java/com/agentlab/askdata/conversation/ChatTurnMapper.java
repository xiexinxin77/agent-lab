package com.agentlab.askdata.conversation;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface ChatTurnMapper {
    int insert(ChatTurn chatTurn);

    /** seq > afterSeq 的轮次，按 seq 升序；afterSeq 传 0 就是全部 */
    List<ChatTurn> selectAfter(@Param("sessionId") String sessionId, @Param("afterSeq") int afterSeq);
}
