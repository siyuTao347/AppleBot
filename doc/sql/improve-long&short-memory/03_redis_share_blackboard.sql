-- ============================================================================
-- 数据库类型：MySQL 8.0+（主业务库 apple_bot）
-- 用途：短期会话共享黑板持久化（随 chat_session 同生共死，解决跨周末/冷启动黑板丢失）
-- 执行前提：已执行 01_mysql_memory_upgrade.sql
-- 说明：仅持久化 7 个业务单据/行程槽位，ongoing_tasks 仍仅保留在 Redis 24h 热态中
-- ============================================================================

USE apple_bot;

ALTER TABLE chat_session
    ADD COLUMN work_state_json JSON NULL
        COMMENT '短期会话共享黑板持久化快照（仅存业务槽位，随会话同生共死）'
        AFTER running_summary;
