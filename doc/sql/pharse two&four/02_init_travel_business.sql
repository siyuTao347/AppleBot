-- AppleBot Phase 2 差旅业务建表脚本
-- 执行前提：已执行 Phase 1 脚本创建 apple_bot 库及 user_account 表（当前已知测试员工：id=1, emp_no='E0001', name='Apple'）

USE apple_bot;

-- 1. 差旅申请单表（ItineraryManageAgent / TravelOrderTools）
CREATE TABLE IF NOT EXISTS travel_order (
    id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '差旅单主键ID',
    order_no     VARCHAR(64)     NOT NULL COMMENT '差旅单号（如 TRV-20261128-0001）',
    user_id      BIGINT UNSIGNED NOT NULL COMMENT '申请人员工ID（关联 user_account.id）',
    emp_no       VARCHAR(64)     NOT NULL COMMENT '申请人工号（冗余便于展示与审计）',
    origin_city  VARCHAR(64)     NOT NULL COMMENT '出发城市',
    dest_city    VARCHAR(64)     NOT NULL COMMENT '目的城市',
    start_date   DATE            NOT NULL COMMENT '出发日期',
    end_date     DATE            NULL COMMENT '返程日期',
    reason       VARCHAR(255)    NULL COMMENT '出差事由',
    status       VARCHAR(32)     NOT NULL DEFAULT 'DRAFT' COMMENT '状态：DRAFT-草稿，PENDING_APPROVAL-审批中，APPROVED-已批准，CANCELLED-已取消',
    created_at   DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no),
    KEY idx_user_status (user_id, status),
    KEY idx_user_dates (user_id, start_date, end_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='差旅申请单表';

-- 2. 行程规划方案表（ItineraryPlanAgent 方案生成与审核结果）
CREATE TABLE IF NOT EXISTS travel_itinerary_plan (
    id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '方案主键ID',
    plan_no          VARCHAR(64)     NOT NULL COMMENT '方案编号（如 PLN-20261128-0001）',
    order_no         VARCHAR(64)     NOT NULL COMMENT '关联差旅单号',
    user_id          BIGINT UNSIGNED NOT NULL COMMENT '所属员工ID（关联 user_account.id）',
    plan_summary     TEXT            NOT NULL COMMENT '方案详情（交通/酒店/时间安排）',
    estimated_amount DECIMAL(10, 2)  NOT NULL DEFAULT 0.00 COMMENT '预估总费用（元）',
    review_status    VARCHAR(32)     NOT NULL DEFAULT 'PENDING' COMMENT '审核状态：PENDING-待审，PASSED-通过，REJECTED-驳回',
    review_comment   TEXT            NULL COMMENT '六维审核/主观评估意见',
    selected         TINYINT         NOT NULL DEFAULT 0 COMMENT '是否被用户选定：1-是，0-否',
    created_at       DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_plan_no (plan_no),
    KEY idx_order_no (order_no),
    KEY idx_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='差旅行程规划方案表';

-- 3. 预订订单表（BookingAgent 机票/酒店预订记录）
CREATE TABLE IF NOT EXISTS travel_booking_order (
    id                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '预订记录主键ID',
    booking_no        VARCHAR(64)     NOT NULL COMMENT '系统预订号（如 BKG-20261128-0001）',
    order_no          VARCHAR(64)     NOT NULL COMMENT '关联差旅单号',
    user_id           BIGINT UNSIGNED NOT NULL COMMENT '下单员工ID（关联 user_account.id）',
    booking_type      VARCHAR(16)     NOT NULL COMMENT '预订类型：FLIGHT-机票，HOTEL-酒店',
    provider_order_no VARCHAR(64)     NULL COMMENT '外部供应商订单号',
    item_title        VARCHAR(255)    NOT NULL COMMENT '预订项描述（如 MU5101 北京-上海）',
    amount            DECIMAL(10, 2)  NOT NULL DEFAULT 0.00 COMMENT '订单金额（元）',
    status            VARCHAR(32)     NOT NULL DEFAULT 'CONFIRMED' COMMENT '状态：CONFIRMED-已确认，CANCELLED-已取消',
    created_at        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_booking_no (booking_no),
    KEY idx_order_no (order_no),
    KEY idx_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='差旅预订订单表';

-- 4. 匹配 user_account (id=1, emp_no='E0001', name='Apple') 的初始化测试数据
INSERT INTO travel_order (order_no, user_id, emp_no, origin_city, dest_city, start_date, end_date, reason, status)
VALUES
    ('TRV-20261128-0001', 1, 'E0001', '北京', '上海', '2026-12-05', '2026-12-07', '华东客户技术交流', 'APPROVED'),
    ('TRV-20261128-0002', 1, 'E0001', '上海', '杭州', '2026-12-12', '2026-12-13', '产品架构评审', 'DRAFT')
ON DUPLICATE KEY UPDATE
    updated_at = CURRENT_TIMESTAMP;
