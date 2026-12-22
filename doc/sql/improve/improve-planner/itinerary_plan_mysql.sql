ALTER TABLE travel_itinerary_plan
    ADD COLUMN plan_detail_json     JSON        NULL COMMENT '结构化行程明细（交通/酒店/算价/打分/避坑依据）' AFTER plan_summary,
    ADD COLUMN pricing_mode         VARCHAR(32) NOT NULL DEFAULT 'ESTIMATED' COMMENT 'REALTIME / PARTIAL_ESTIMATE / ESTIMATED' AFTER estimated_amount,
    ADD COLUMN candidate_expires_at DATETIME    NULL COMMENT '实时候选报价有效截止时间' AFTER pricing_mode;