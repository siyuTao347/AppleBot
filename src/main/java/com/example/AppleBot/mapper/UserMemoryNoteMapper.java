package com.example.AppleBot.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.AppleBot.entity.pojo.UserMemoryNote;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface UserMemoryNoteMapper extends BaseMapper<UserMemoryNote> {

    /** 冷启动兜底：按时间倒序读取最近几条尚未做梦的笔记内容 */
    @Select("SELECT content FROM user_memory_note WHERE user_id = #{userId} AND processed = 0 ORDER BY id DESC LIMIT #{limit}")
    List<String> selectRecentPendingContents(@Param("userId") Long userId, @Param("limit") int limit);

    /** Dreaming 拉取待处理笔记：必须按时间正序，确保新覆盖旧逻辑可靠 */
    @Select("SELECT * FROM user_memory_note WHERE user_id = #{userId} AND processed = 0 ORDER BY id ASC LIMIT #{limit}")
    List<UserMemoryNote> selectUnprocessedByUserId(@Param("userId") Long userId, @Param("limit") int limit);

    @Select("SELECT COUNT(1) FROM user_memory_note WHERE user_id = #{userId} AND processed = 0")
    int countUnprocessedByUserId(@Param("userId") Long userId);

    @Update("UPDATE user_memory_note SET processed = 1, status = #{status}, processed_at = #{processedAt} WHERE id = #{id}")
    int markProcessed(@Param("id") Long id, @Param("status") String status, @Param("processedAt") LocalDateTime processedAt);

    /** 查询当前生效的 ACTIVE 一手原始偏好账本（按时间正序，控制单次提示词上限） */
    @Select("SELECT * FROM user_memory_note WHERE user_id = #{userId} AND processed = 1 AND status = 'ACTIVE' ORDER BY id ASC LIMIT #{limit}")
    List<UserMemoryNote> selectActiveByUserId(@Param("userId") Long userId, @Param("limit") int limit);

    /** 跨批状态迁移：将已被新偏好覆盖或去重淘汰的既有 ACTIVE 笔记更新为 SUPERSEDED/NOISE */
    @Update("UPDATE user_memory_note SET status = #{status} WHERE id = #{id} AND processed = 1")
    int updateProcessedStatus(@Param("id") Long id, @Param("status") String status);

    /** 兜底扫描：找出超过 15 分钟仍未消化的用户 */
    @Select("SELECT DISTINCT user_id FROM user_memory_note WHERE processed = 0 AND created_at < #{before} LIMIT #{limit}")
    List<Long> selectUsersWithStaleUnprocessed(@Param("before") LocalDateTime before, @Param("limit") int limit);
}
