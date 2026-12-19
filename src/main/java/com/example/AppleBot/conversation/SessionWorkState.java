package com.example.AppleBot.conversation;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

public record SessionWorkState(
        String orderNo,
        String planNo,
        String bookingNo,
        String originCity,
        String destCity,
        String startDate,
        String endDate,
        String ongoingTasks) {
    public static final String KEY_ORDER_NO = "order_no";
    public static final String KEY_PLAN_NO = "plan_no";
    public static final String KEY_BOOKING_NO = "booking_no";
    public static final String KEY_ORIGIN_CITY = "origin_city";
    public static final String KEY_DEST_CITY = "dest_city";
    public static final String KEY_START_DATE = "start_date";
    public static final String KEY_END_DATE = "end_date";
    public static final String KEY_ONGOING_TASKS = "ongoing_tasks";

    private static final Set<String> PERSISTENT_KEYS = Set.of(
            KEY_ORDER_NO, KEY_PLAN_NO, KEY_BOOKING_NO,
            KEY_ORIGIN_CITY, KEY_DEST_CITY, KEY_START_DATE, KEY_END_DATE);

    public static boolean isPersistentKey(String key) {
        return key != null && PERSISTENT_KEYS.contains(key);
    }

    public static SessionWorkState fromMap(Map<String, String> map) {
        if (map == null || map.isEmpty()) {
            return new SessionWorkState(null, null, null, null, null, null, null, null);
        }
        return new SessionWorkState(
                map.get(KEY_ORDER_NO), map.get(KEY_PLAN_NO), map.get(KEY_BOOKING_NO),
                map.get(KEY_ORIGIN_CITY), map.get(KEY_DEST_CITY),
                map.get(KEY_START_DATE), map.get(KEY_END_DATE),
                map.get(KEY_ONGOING_TASKS));
    }

    /** 仅导出需要随会话持久化到 MySQL 的业务槽位（排除强时效的 ongoing_tasks）。 */
    public Map<String, String> toPersistentMap() {
        Map<String, String> out = new LinkedHashMap<>();
        putIfNotBlank(out, KEY_ORDER_NO, orderNo);
        putIfNotBlank(out, KEY_PLAN_NO, planNo);
        putIfNotBlank(out, KEY_BOOKING_NO, bookingNo);
        putIfNotBlank(out, KEY_ORIGIN_CITY, originCity);
        putIfNotBlank(out, KEY_DEST_CITY, destCity);
        putIfNotBlank(out, KEY_START_DATE, startDate);
        putIfNotBlank(out, KEY_END_DATE, endDate);
        return out;
    }

    public boolean isEmpty() {
        return orderNo == null && planNo == null && bookingNo == null
                && originCity == null && destCity == null
                && startDate == null && endDate == null && ongoingTasks == null;
    }

    private static void putIfNotBlank(Map<String, String> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value.trim());
        }
    }
}
