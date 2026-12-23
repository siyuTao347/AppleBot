package com.example.AppleBot.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.AppleBot.entity.pojo.ChatSession;
import com.example.AppleBot.entity.record.ChatSummarySegment;
import com.example.AppleBot.entity.record.ChatTurnContext;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ChatSessionMapper extends BaseMapper<ChatSession> {
    @Select("""
            SELECT c.user_id, c.session_id FROM chat_session c
            WHERE c.session_id > #{after} AND EXISTS (
                SELECT 1 FROM chat_turn t
                WHERE t.user_id = c.user_id AND t.session_id = c.session_id
                  AND t.status = 'COMPLETED' AND t.id > c.summary_upto_turn_id
                LIMIT 1 OFFSET #{offset}
            )
            ORDER BY c.session_id LIMIT 32
            """)
    List<ChatTurnContext> summaryBacklog(@Param("after") String after, @Param("offset") int offset);

    @Insert("""
            INSERT INTO chat_summary_segment (user_id, session_id, start_turn_id, end_turn_id, summary)
            VALUES (#{userId}, #{sessionId}, #{start}, #{end}, #{summary})
            """)
    int insertSegment(@Param("userId") Long userId, @Param("sessionId") String sessionId,
                      @Param("start") long start, @Param("end") long end, @Param("summary") String summary);

    @Select("""
            SELECT id, summary FROM chat_summary_segment
            WHERE user_id = #{userId} AND session_id = #{sessionId}
              AND end_turn_id <= #{watermark} AND id < #{beforeId}
            ORDER BY end_turn_id DESC LIMIT #{limit}
            """)
    List<ChatSummarySegment> listSegments(@Param("userId") Long userId, @Param("sessionId") String sessionId,
                                          @Param("watermark") long watermark, @Param("beforeId") long beforeId,
                                          @Param("limit") int limit);
}
