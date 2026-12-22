package com.example.AppleBot.entity.record;

import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.Set;

public record TravelPolicy(
        String cityTier,
        BigDecimal hotelNightlyCap,
        BigDecimal dailyTotalCap,
        Set<String> allowedFlightCabins,
        Set<String> allowedTrainSeats,
        Set<String> allowedPropertyTypes
) {
    public static final BigDecimal
            DEFAULT_DAILY_TOTAL_CAP = new
            BigDecimal("1200");
    public static final BigDecimal
            TIER_1_HOTEL_CAP = new BigDecimal("700");
    public static final BigDecimal
            NEW_TIER_1_HOTEL_CAP = new
            BigDecimal("550");
    public static final BigDecimal
            OTHER_HOTEL_CAP = new BigDecimal("450");
    public static final String
            ALLOWED_CURRENCY = "CNY";

    public static final Set<String>
            DEFAULT_FLIGHT_CABINS = Set.of("ECONOMY");
    public static final Set<String>
            DEFAULT_TRAIN_SEATS =
            Set.of("SECOND_CLASS");
    public static final Set<String>
            DEFAULT_PROPERTY_TYPES = Set.of("HOTELS");

    private static final Set<String>
            TIER_1_CITIES = Set.of("北京", "上海",
            "广州", "深圳");
    private static final Set<String>
            NEW_TIER_1_AND_CAPITALS = Set.of(
            "杭州", "成都", "重庆", "武汉",
            "西安", "苏州", "南京", "天津",
            "郑州", "长沙",
            "东莞", "佛山", "宁波", "青岛",
            "沈阳", "合肥", "昆明", "福州",
            "厦门", "济南",
            "哈尔滨", "长春", "石家庄",
            "太原", "南昌", "南宁", "贵阳",
            "海口", "兰州", "银川",
            "西宁", "呼和浩特", "乌鲁木齐",
            "拉萨", "大连", "无锡", "泉州"
    );

    public static TravelPolicy
    defaultForCity(String destCity) {
        String city = normalizeCity(destCity);
        if (TIER_1_CITIES.contains(city)) {
            return new TravelPolicy("TIER_1",
                    TIER_1_HOTEL_CAP,
                    DEFAULT_DAILY_TOTAL_CAP,
                    DEFAULT_FLIGHT_CABINS,
                    DEFAULT_TRAIN_SEATS,
                    DEFAULT_PROPERTY_TYPES);
        }
        if
        (NEW_TIER_1_AND_CAPITALS.contains(city
        )) {
            return new
                    TravelPolicy("NEW_TIER_1",
                    NEW_TIER_1_HOTEL_CAP,
                    DEFAULT_DAILY_TOTAL_CAP,
                    DEFAULT_FLIGHT_CABINS,
                    DEFAULT_TRAIN_SEATS,
                    DEFAULT_PROPERTY_TYPES);
        }
        return new TravelPolicy("OTHER",
                OTHER_HOTEL_CAP,
                DEFAULT_DAILY_TOTAL_CAP,
                DEFAULT_FLIGHT_CABINS,
                DEFAULT_TRAIN_SEATS,
                DEFAULT_PROPERTY_TYPES);
    }

    private static String normalizeCity(String
                                                raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 2 &&
                trimmed.endsWith("市")) {
            return trimmed.substring(0,
                    trimmed.length() - 1);
        }
        return trimmed;
    }
}