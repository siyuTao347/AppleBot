package com.example.AppleBot.conversation;

import com.example.AppleBot.tools.middleware.travelHook.PromptInjectionGuardMiddleware;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record SessionWorkState(
        @JsonProperty("active_order_no") String activeOrderNo,
        Map<String, OrderState> orders,
        @JsonIgnore String ongoingTasks) {
    public static final String KEY_ORDER_NO = "order_no";
    public static final String KEY_PLAN_NO = "plan_no";
    public static final String KEY_BOOKING_NO = "booking_no";
    public static final String KEY_BOOKING_NOS = "booking_nos";
    public static final String KEY_ORIGIN_CITY = "origin_city";
    public static final String KEY_DEST_CITY = "dest_city";
    public static final String KEY_START_DATE = "start_date";
    public static final String KEY_END_DATE = "end_date";
    public static final String KEY_ONGOING_TASKS = "ongoing_tasks";

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int MAX_BOOKINGS = 8;
    private static final int MAX_OTHER_ORDER_IDS = 8;

    public SessionWorkState {
        orders = orders == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(orders));
        if (orders.entrySet().stream().anyMatch(e -> !validId(e.getKey()) || e.getValue() == null)
                || (activeOrderNo != null && !orders.containsKey(activeOrderNo))) {
            throw new IllegalArgumentException("会话订单索引无效");
        }
        ongoingTasks = clean(ongoingTasks);
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record OrderState(String planNo, List<String> bookingNos, String originCity, String destCity,
                             String startDate, String endDate) {
        public OrderState {
            planNo = clean(planNo);
            originCity = clean(originCity);
            destCity = clean(destCity);
            startDate = clean(startDate);
            endDate = clean(endDate);
            List<String> ids = bookingNos == null ? List.of()
                    : bookingNos.stream().filter(SessionWorkState::validId).distinct().toList();
            bookingNos = ids.subList(Math.max(0, ids.size() - MAX_BOOKINGS), ids.size());
        }

        public String bookingNo() {
            return bookingNos.isEmpty() ? null : bookingNos.getLast();
        }

        private OrderState merge(Map<String, String> patch) {
            List<String> ids = new ArrayList<>(bookingNos);
            String added = patch.get(KEY_BOOKING_NO);
            if (validId(added)) {
                ids.remove(added);
                ids.add(added);
            }
            return new OrderState(patch.getOrDefault(KEY_PLAN_NO, planNo), ids,
                    patch.getOrDefault(KEY_ORIGIN_CITY, originCity), patch.getOrDefault(KEY_DEST_CITY, destCity),
                    patch.getOrDefault(KEY_START_DATE, startDate), patch.getOrDefault(KEY_END_DATE, endDate));
        }
    }

    // 旧 Redis Hash 和旧 MySQL 快照共用顶层的单据字段。
    public static SessionWorkState fromMap(Map<String, String> flat) {
        String order = flat.get(KEY_ORDER_NO);
        String tasks = flat.get(KEY_ONGOING_TASKS);
        if (!validId(order)) {
            return new SessionWorkState(null, Map.of(), tasks);
        }
        String ids = flat.get(KEY_BOOKING_NOS);
        if (!StringUtils.hasText(ids)) {
            ids = flat.get(KEY_BOOKING_NO);
        }
        var state = new OrderState(flat.get(KEY_PLAN_NO), ids == null ? List.of() : List.of(ids.split(",")),
                flat.get(KEY_ORIGIN_CITY), flat.get(KEY_DEST_CITY), flat.get(KEY_START_DATE), flat.get(KEY_END_DATE));
        return new SessionWorkState(order, Map.of(order, state), tasks);
    }

    SessionWorkState merge(String orderNo, Map<String, String> patch) {
        var updated = new LinkedHashMap<>(orders);
        OrderState previous = updated.remove(orderNo);
        if (previous == null) {
            previous = new OrderState(null, List.of(), null, null, null, null);
        }
        updated.put(orderNo, previous.merge(patch));
        return new SessionWorkState(orderNo, updated, ongoingTasks);
    }

    SessionWorkState cancel(String orderNo, String bookingNo) {
        OrderState order = orders.get(orderNo);
        if (order == null || !order.bookingNos().contains(bookingNo)) {
            return this;
        }
        var ids = new ArrayList<>(order.bookingNos());
        ids.remove(bookingNo);
        var updated = new LinkedHashMap<>(orders);
        updated.put(orderNo, new OrderState(order.planNo(), ids, order.originCity(), order.destCity(),
                order.startDate(), order.endDate()));
        return new SessionWorkState(activeOrderNo, updated, ongoingTasks);
    }

    public OrderState activeOrder() {
        return activeOrderNo == null ? null : orders.get(activeOrderNo);
    }

    /** 主控和路由共享相同的有限视图，其他单据仅提供单号。 */
    public Map<String, String> promptFields() {
        var fields = new LinkedHashMap<String, String>();
        OrderState order = activeOrder();
        if (order != null) {
            fields.put(KEY_ORDER_NO, activeOrderNo);
            fields.put(KEY_PLAN_NO, order.planNo());
            fields.put(KEY_BOOKING_NO, order.bookingNo());
            if (order.bookingNos().size() > 1) {
                fields.put(KEY_BOOKING_NOS, String.join(",", order.bookingNos()));
            }
            fields.put(KEY_ORIGIN_CITY, order.originCity());
            fields.put(KEY_DEST_CITY, order.destCity());
            fields.put(KEY_START_DATE, order.startDate());
            fields.put(KEY_END_DATE, order.endDate());
            fields.values().removeIf(v -> v == null);
        }
        if (orders.size() > 1) {
            fields.put("other_order_nos", new ArrayList<>(orders.keySet()).reversed().stream()
                    .filter(id -> !id.equals(activeOrderNo)).limit(MAX_OTHER_ORDER_IDS).collect(Collectors.joining(",")));
        }
        return fields;
    }

    @JsonIgnore
    public boolean isEmpty() {
        return orders.isEmpty() && ongoingTasks == null;
    }

    static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    static String clean(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        String safe = PromptInjectionGuardMiddleware.escapeControlTags(value.trim());
        return safe.substring(0, Math.min(300, safe.length()));
    }
}
