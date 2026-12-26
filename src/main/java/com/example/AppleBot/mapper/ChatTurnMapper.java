package com.example.AppleBot.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.AppleBot.entity.pojo.ChatTurn;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChatTurnMapper extends BaseMapper<ChatTurn> {
    @Select("""
            SELECT id, LEFT(question, #{chars}) AS question, LEFT(answer, #{chars}) AS answer
            FROM chat_turn
            WHERE user_id = #{userId} AND session_id = #{sessionId}
              AND status = 'COMPLETED' AND id > #{after}
            ORDER BY id LIMIT #{limit}
            """)
    List<ChatTurn> selectPendingTurns(@Param("userId") Long userId, @Param("sessionId") String sessionId,
                                      @Param("after") long after, @Param("chars") int chars, @Param("limit") int limit);

    @Select("""
            SELECT id, LEFT(question, #{chars}) AS question, LEFT(answer, #{chars}) AS answer
            FROM chat_turn
            WHERE user_id = #{userId} AND session_id = #{sessionId}
              AND status = 'COMPLETED' AND id > #{after} AND id < #{before}
            ORDER BY id LIMIT #{limit}
            """)
    List<ChatTurn> selectPendingTurnsBefore(@Param("userId") Long userId, @Param("sessionId") String sessionId,
                                            @Param("after") long after, @Param("before") long before,
                                            @Param("chars") int chars, @Param("limit") int limit);

    @Select("""
            SELECT t.id, LEFT(t.question, #{chars}) AS question, LEFT(t.answer, #{chars}) AS answer
            FROM chat_summary_segment s JOIN chat_turn t
              ON t.user_id = s.user_id AND t.session_id = s.session_id
             AND t.id BETWEEN s.start_turn_id AND s.end_turn_id
            WHERE s.user_id = #{userId} AND s.session_id = #{sessionId} AND s.id = #{segmentId}
              AND t.status = 'COMPLETED'
            ORDER BY t.id LIMIT #{limit}
            """)
    List<ChatTurn> selectSegmentTurns(@Param("userId") Long userId, @Param("sessionId") String sessionId,
                                      @Param("segmentId") long segmentId, @Param("chars") int chars,
                                      @Param("limit") int limit);
}
