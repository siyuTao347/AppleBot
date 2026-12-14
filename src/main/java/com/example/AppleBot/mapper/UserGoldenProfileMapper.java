package com.example.AppleBot.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.AppleBot.entity.pojo.UserGoldenProfile;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface UserGoldenProfileMapper extends BaseMapper<UserGoldenProfile> {

    @Update("""
            UPDATE user_golden_profile
            SET summary_text = #{summary}, version = version + 1, last_dream_at = #{lastDreamAt}
            WHERE user_id = #{userId} AND version = #{expectedVersion}
            """)
    int updateSummaryWithVersion(@Param("userId") Long userId,
                                 @Param("summary") String summary,
                                 @Param("expectedVersion") int expectedVersion,
                                 @Param("lastDreamAt") LocalDateTime lastDreamAt);
}
