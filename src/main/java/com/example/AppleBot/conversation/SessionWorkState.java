package com.example.AppleBot.conversation;

import java.util.Map;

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

    public boolean isEmpty() {
        return orderNo == null && planNo == null && bookingNo == null
                && originCity == null && destCity == null
                && startDate == null && endDate == null && ongoingTasks == null;
    }
}
