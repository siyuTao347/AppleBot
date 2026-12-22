package com.example.AppleBot.tools.planner;

import com.example.AppleBot.tools.middleware.travelHook.McpQueryGuardSupport;
import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 将 12306 / fli / stays 三路 MCP 的异构输出容错解析为标准化候选模型。
 */
@Slf4j
@Component
public class SearchResultConverter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern MONEY_YUAN_PATTERN = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*元");
    private static final Pattern MONEY_PATTERN = Pattern.compile("(\\d+(?:\\.\\d+)?)");
    private static final Pattern TRAIN_CODE_PATTERN = Pattern.compile("\\b([GDCZTKYL]\\d{1,4})\\b");
    private static final Pattern TIME_HHMM_PATTERN = Pattern.compile("\\b(\\d{1,2}:\\d{2})\\b");
    private static final Pattern TRAIN_SEAT_PRICE_PATTERN = Pattern.compile(
            "(二等座|一等座|商务座|硬座|硬卧|软卧|无座)([^\\n]*)");
    private static final Pattern TRAIN_DURATION_HHMM_PATTERN = Pattern.compile("(?:历时|用时)[:：]?\\s*(\\d{1,2}:\\d{2})");
    private static final Pattern DURATION_CN_PATTERN = Pattern.compile("(?:(\\d+)\\s*(?:小时|时|h))?\\s*(?:(\\d+)\\s*(?:分|分钟|m))?");
    private static final Pattern TELECODE_PATTERN = Pattern.compile("\\b([A-Z]{3})\\b");
    private static final List<DateTimeFormatter> DATETIME_FORMATTERS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE_TIME,
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    );

    public String extractText(McpSchema.CallToolResult result) {
        if (result == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (result.content() != null) {
            for (McpSchema.Content item : result.content()) {
                if (item instanceof McpSchema.TextContent tc && StringUtils.hasText(tc.text())) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(tc.text());
                }
            }
        }
        if (sb.isEmpty() && result.structuredContent() != null) {
            try {
                return MAPPER.writeValueAsString(result.structuredContent());
            } catch (Exception e) {
                log.debug("序列化 structuredContent 失败: {}", e.getMessage());
            }
        }
        return sb.toString();
    }

    public Map<String, String> parseCityStationCodes(String rawText) {
        Map<String, String> codes = new LinkedHashMap<>();
        if (!StringUtils.hasText(rawText) || McpQueryGuardSupport.isSoftFailure(rawText)) {
            return codes;
        }
        Optional<JsonNode> rootOpt = tryParseJson(rawText);
        if (rootOpt.isPresent()) {
            JsonNode root = rootOpt.get();
            if (root.isObject()) {
                root.fields().forEachRemaining(e -> {
                    if (e.getValue().isTextual() && TELECODE_PATTERN.matcher(e.getValue().asText().trim()).matches()) {
                        codes.put(normalizeCityName(e.getKey()), e.getValue().asText().trim());
                    } else if (e.getValue().isObject()) {
                        String code = firstText(e.getValue(), "station_code", "code", "telecode");
                        if (TELECODE_PATTERN.matcher(code).matches()) {
                            codes.put(normalizeCityName(e.getKey()), code);
                        }
                    }
                });
                JsonNode items = findArrayNode(root, "stations", "data", "results");
                if (items != null) {
                    for (JsonNode item : items) {
                        String city = firstText(item, "city", "station_name", "name");
                        String code = firstText(item, "station_code", "code", "telecode");
                        if (StringUtils.hasText(city) && TELECODE_PATTERN.matcher(code).matches()) {
                            codes.put(normalizeCityName(city), code);
                        }
                    }
                }
            } else if (root.isArray()) {
                for (JsonNode item : root) {
                    String city = firstText(item, "city", "station_name", "name");
                    String code = firstText(item, "station_code", "code", "telecode");
                    if (StringUtils.hasText(city) && TELECODE_PATTERN.matcher(code).matches()) {
                        codes.put(normalizeCityName(city), code);
                    }
                }
            }
        }
        if (codes.isEmpty()) {
            for (String line : rawText.split("\\R")) {
                Matcher codeMatcher = TELECODE_PATTERN.matcher(line);
                if (codeMatcher.find()) {
                    String cityPart = line.substring(0, codeMatcher.start()).replaceAll("[:：|\\s-]+$", "").trim();
                    if (StringUtils.hasText(cityPart)) {
                        codes.put(normalizeCityName(cityPart), codeMatcher.group(1));
                    }
                }
            }
        }
        return codes;
    }

    public List<TransportCandidate> parseTrainTickets(String rawText, LocalDate travelDate, String sourceTool) {
        if (!StringUtils.hasText(rawText) || McpQueryGuardSupport.isSoftFailure(rawText)) {
            return List.of();
        }
        List<TransportCandidate> results = parseTrainJson(rawText, travelDate, sourceTool);
        if (!results.isEmpty()) {
            return results;
        }
        return parseTrainTextLines(rawText, travelDate, sourceTool);
    }

    public List<TransportCandidate> parseFlights(String rawText, LocalDate travelDate, String sourceTool) {
        if (!StringUtils.hasText(rawText) || McpQueryGuardSupport.isSoftFailure(rawText)) {
            return List.of();
        }
        Optional<JsonNode> rootOpt = tryParseJson(rawText);
        if (rootOpt.isEmpty()) {
            return List.of();
        }
        JsonNode items = findArrayNode(rootOpt.get(), "flights", "offers", "results", "itineraries", "data");
        if (items == null) {
            return List.of();
        }
        List<TransportCandidate> list = new ArrayList<>();
        int idx = 1;
        for (JsonNode item : items) {
            TransportCandidate candidate = parseFlightNode(item, travelDate, sourceTool, idx++);
            if (candidate != null) {
                list.add(candidate);
            }
        }
        return List.copyOf(list);
    }

    public List<HotelCandidate> parseHotels(String rawText, int nights, String sourceTool) {
        if (!StringUtils.hasText(rawText) || McpQueryGuardSupport.isSoftFailure(rawText)) {
            return List.of();
        }
        Optional<JsonNode> rootOpt = tryParseJson(rawText);
        if (rootOpt.isEmpty()) {
            return List.of();
        }
        JsonNode items = findArrayNode(rootOpt.get(), "hotels", "properties", "results", "data");
        if (items == null) {
            return List.of();
        }
        int safeNights = Math.max(1, nights);
        List<HotelCandidate> list = new ArrayList<>();
        int idx = 1;
        for (JsonNode item : items) {
            HotelCandidate hotel = parseHotelNode(item, safeNights, idx++);
            if (hotel != null) {
                list.add(hotel);
            }
        }
        return List.copyOf(list);
    }

    private List<TransportCandidate> parseTrainJson(String rawText, LocalDate travelDate, String sourceTool) {
        Optional<JsonNode> rootOpt = tryParseJson(rawText);
        if (rootOpt.isEmpty()) {
            return List.of();
        }
        JsonNode items = findArrayNode(rootOpt.get(), "trains", "tickets", "data", "list", "items");
        if (items == null) {
            return List.of();
        }
        List<TransportCandidate> list = new ArrayList<>();
        int idx = 1;
        for (JsonNode item : items) {
            String code = firstText(item, "station_train_code", "train_no", "trainNo", "code");
            if (!StringUtils.hasText(code)) {
                continue;
            }
            String departHub = firstText(item, "from_station_name", "from_station", "fromStation", "start_station_name");
            String arriveHub = firstText(item, "to_station_name", "to_station", "toStation", "end_station_name");
            LocalDateTime departTime = parseTimeOnDate(
                    firstText(item, "start_time", "depart_time", "departTime", "departure_time"), travelDate);
            LocalDateTime arriveTime = parseTimeOnDate(
                    firstText(item, "arrive_time", "arriveTime", "arrival_time"), travelDate);
            int duration = parseDurationMinutes(firstText(item, "lishi", "duration", "run_time", "duration_minutes"));
            arriveTime = adjustArrival(departTime, arriveTime, duration);
            duration = resolveDuration(departTime, arriveTime, duration);

            SeatPrice seatPrice = extractTrainSeatPrice(item);
            if (seatPrice.price() == null) {
                continue;
            }
            list.add(new TransportCandidate(
                    "trn-" + idx++,
                    "TRAIN",
                    code,
                    "铁路",
                    departHub,
                    arriveHub,
                    departTime,
                    arriveTime,
                    duration,
                    seatPrice.normalizedSeat(),
                    seatPrice.price(),
                    "CNY",
                    sourceTool
            ));
        }
        return List.copyOf(list);
    }

    private List<TransportCandidate> parseTrainTextLines(String rawText, LocalDate travelDate, String sourceTool) {
        List<List<String>> blocks = groupTrainBlocks(rawText);
        List<TransportCandidate> list = new ArrayList<>();
        int idx = 1;
        for (List<String> block : blocks) {
            String header = block.getFirst().replaceAll("\\(telecode:[^)]+\\)", "").trim();
            Matcher codeMatcher = TRAIN_CODE_PATTERN.matcher(header);
            if (!codeMatcher.find()) {
                continue;
            }
            String code = codeMatcher.group(1);
            Matcher timeMatcher = TIME_HHMM_PATTERN.matcher(header);
            LocalDateTime departTime = timeMatcher.find() ? parseTimeOnDate(timeMatcher.group(1), travelDate) : null;
            LocalDateTime arriveTime = timeMatcher.find() ? parseTimeOnDate(timeMatcher.group(1), travelDate) : null;
            arriveTime = adjustArrival(departTime, arriveTime, 0);
            int parsedDur = extractDurationFromText(header);
            int duration = resolveDuration(departTime, arriveTime, parsedDur);

            SeatPrice seatPrice = extractTrainSeatFromBlock(block);
            if (seatPrice.price() == null) {
                continue;
            }
            String[] stations = extractStationsFromLine(header, codeMatcher.end());
            list.add(new TransportCandidate(
                    "trn-" + idx++,
                    "TRAIN",
                    code,
                    "铁路",
                    stations[0],
                    stations[1],
                    departTime,
                    arriveTime,
                    duration,
                    seatPrice.normalizedSeat(),
                    seatPrice.price(),
                    "CNY",
                    sourceTool
            ));
        }
        return List.copyOf(list);
    }

    private static List<List<String>> groupTrainBlocks(String rawText) {
        List<List<String>> blocks = new ArrayList<>();
        List<String> current = null;
        for (String rawLine : rawText.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("车次|")) {
                continue;
            }
            if (TRAIN_CODE_PATTERN.matcher(line).find() && TIME_HHMM_PATTERN.matcher(line).find()) {
                if (current != null) {
                    blocks.add(current);
                }
                current = new ArrayList<>();
                current.add(line);
            } else if (current != null) {
                current.add(line);
            }
        }
        if (current != null) {
            blocks.add(current);
        }
        return blocks;
    }

    private TransportCandidate parseFlightNode(JsonNode item, LocalDate travelDate, String sourceTool, int idx) {
        if (item == null || !item.isObject()) {
            return null;
        }
        JsonNode legs = item.has("legs") && item.get("legs").isArray() ? item.get("legs")
                : (item.has("segments") && item.get("segments").isArray() ? item.get("segments") : null);

        String code;
        String carrier;
        String departHub;
        String arriveHub;
        LocalDateTime departTime;
        LocalDateTime arriveTime;
        int duration;

        if (legs != null && !legs.isEmpty()) {
            JsonNode first = legs.get(0);
            JsonNode last = legs.get(legs.size() - 1);
            departHub = firstText(first, "departure_airport", "departure_airport_code", "origin", "from");
            arriveHub = firstText(last, "arrival_airport", "arrival_airport_code", "destination", "to");
            departTime = parseTimeOnDate(firstText(first, "departure_time", "depart_time", "departure_datetime"), travelDate);
            arriveTime = parseTimeOnDate(firstText(last, "arrival_time", "arrive_time", "arrival_datetime"), travelDate);
            carrier = firstText(first, "airline", "carrier", "airline_name");
            List<String> flightNos = new ArrayList<>();
            int summedDuration = 0;
            for (JsonNode leg : legs) {
                String fn = firstText(leg, "flight_number", "flight_no", "code");
                if (StringUtils.hasText(fn)) {
                    flightNos.add(fn);
                }
                summedDuration += parseDurationMinutes(firstText(leg, "duration", "duration_minutes"));
            }
            code = String.join("/", flightNos);
            int topDuration = parseDurationMinutes(firstText(item, "duration", "total_duration", "duration_minutes"));
            duration = topDuration > 0 ? topDuration : summedDuration;
        } else {
            code = firstText(item, "flight_number", "flight_no", "code", "flight");
            carrier = firstText(item, "airline", "carrier", "airline_name");
            departHub = firstText(item, "departure_airport", "origin", "from");
            arriveHub = firstText(item, "arrival_airport", "destination", "to");
            departTime = parseTimeOnDate(firstText(item, "departure_time", "depart_time", "departure_datetime"), travelDate);
            arriveTime = parseTimeOnDate(firstText(item, "arrival_time", "arrive_time", "arrival_datetime"), travelDate);
            duration = parseDurationMinutes(firstText(item, "duration", "total_duration", "duration_minutes"));
        }

        if (!StringUtils.hasText(code) && !StringUtils.hasText(carrier)) {
            return null;
        }
        arriveTime = adjustArrival(departTime, arriveTime, duration);
        duration = resolveDuration(departTime, arriveTime, duration);

        MoneyWithCurrency priceInfo = extractMoneyWithCurrency(item, "CNY",
                "price", "total_price", "amount", "fare");
        if (priceInfo.amount() == null) {
            return null;
        }
        BigDecimal priceCny = "CNY".equalsIgnoreCase(priceInfo.currency()) ? priceInfo.amount() : null;
        String cabin = normalizeCabin(firstText(item, "cabin_class", "seat_type", "seatType", "cabin"));

        return new TransportCandidate(
                "flt-" + idx,
                "FLIGHT",
                StringUtils.hasText(code) ? code : carrier,
                carrier,
                departHub,
                arriveHub,
                departTime,
                arriveTime,
                duration,
                cabin,
                priceCny,
                priceInfo.currency(),
                sourceTool
        );
    }

    private HotelCandidate parseHotelNode(JsonNode item, int nights, int idx) {
        if (item == null || !item.isObject()) {
            return null;
        }
        String name = firstText(item, "name", "hotel", "hotel_name", "title");
        if (!StringUtils.hasText(name)) {
            return null;
        }
        String entityKey = firstText(item, "entity_key", "hotel_id", "id");
        String area = firstText(item, "area", "district", "neighborhood", "location", "address");
        String propertyType = firstText(item, "property_type", "type");
        if (!StringUtils.hasText(propertyType)) {
            propertyType = "HOTELS";
        } else {
            propertyType = propertyType.toUpperCase(Locale.ROOT);
        }
        Double rating = parseDouble(item, "rating", "overall_rating", "score");

        String precision = "LIST_ESTIMATE";
        MoneyWithCurrency money = extractLowestRoomPrice(item);
        if (money.amount() != null) {
            precision = "ROOM_EXACT";
        } else {
            money = extractMoneyWithCurrency(item, "CNY",
                    "display_price", "price_per_night", "nightly_price", "price", "rate");
        }
        if (money.amount() == null || !"CNY".equalsIgnoreCase(money.currency())) {
            return null;
        }
        BigDecimal total = money.amount().multiply(BigDecimal.valueOf(nights));
        return new HotelCandidate(
                "htl-" + idx,
                entityKey,
                name,
                area,
                money.amount(),
                nights,
                total,
                rating,
                propertyType,
                precision
        );
    }

    private MoneyWithCurrency extractLowestRoomPrice(JsonNode hotelItem) {
        JsonNode rooms = hotelItem.get("rooms");
        if (rooms == null || !rooms.isArray() || rooms.isEmpty()) {
            return new MoneyWithCurrency(null, "CNY");
        }
        String hotelCurrency = firstText(hotelItem, "currency");
        BigDecimal min = null;
        String chosenCurrency = StringUtils.hasText(hotelCurrency) ? hotelCurrency.toUpperCase(Locale.ROOT) : "CNY";
        for (JsonNode room : rooms) {
            MoneyWithCurrency candidate = extractMoneyWithCurrency(room, chosenCurrency,
                    "price", "nightly_price", "display_price", "rate");
            if (candidate.amount() != null && "CNY".equalsIgnoreCase(candidate.currency())) {
                if (min == null || candidate.amount().compareTo(min) < 0) {
                    min = candidate.amount();
                    chosenCurrency = candidate.currency();
                }
            }
        }
        return new MoneyWithCurrency(min, chosenCurrency);
    }

    private MoneyWithCurrency extractMoneyWithCurrency(JsonNode node, String defaultCurrency, String... keys) {
        String explicitCurrency = firstText(node, "currency", "currency_code");
        String resolvedCurrency = StringUtils.hasText(explicitCurrency)
                ? explicitCurrency.toUpperCase(Locale.ROOT)
                : defaultCurrency;
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val == null || val.isNull()) {
                continue;
            }
            if (val.isObject()) {
                String nestedCurr = firstText(val, "currency", "currency_code");
                if (StringUtils.hasText(nestedCurr)) {
                    resolvedCurrency = nestedCurr.toUpperCase(Locale.ROOT);
                }
                BigDecimal nestedAmt = parseMoneyText(firstText(val, "amount", "value", "price"));
                if (nestedAmt != null) {
                    return new MoneyWithCurrency(nestedAmt, resolvedCurrency);
                }
            } else {
                String text = val.asText();
                if (text.contains("$") || text.toUpperCase(Locale.ROOT).contains("USD")) {
                    resolvedCurrency = "USD";
                }
                BigDecimal amt = parseMoneyText(text);
                if (amt != null) {
                    return new MoneyWithCurrency(amt, resolvedCurrency);
                }
            }
        }
        return new MoneyWithCurrency(null, resolvedCurrency);
    }

    private SeatPrice extractTrainSeatPrice(JsonNode item) {
        JsonNode prices = item.get("prices");
        if (prices != null && prices.isArray()) {
            SeatPrice best = null;
            for (JsonNode p : prices) {
                String seatName = firstText(p, "seat_name", "seatType", "name", "type");
                BigDecimal price = parseMoneyText(firstText(p, "price", "amount"));
                if (price != null) {
                    String norm = normalizeTrainSeat(seatName);
                    if ("SECOND_CLASS".equals(norm)) {
                        return new SeatPrice(norm, price);
                    }
                    if (best == null) {
                        best = new SeatPrice(norm, price);
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        BigDecimal secondClass = parseMoneyText(firstText(item, "ze_price", "second_class_price", "二等座", "硬座"));
        if (secondClass != null) {
            return new SeatPrice("SECOND_CLASS", secondClass);
        }
        BigDecimal firstClass = parseMoneyText(firstText(item, "zy_price", "first_class_price", "一等座"));
        if (firstClass != null) {
            return new SeatPrice("FIRST_CLASS", firstClass);
        }
        BigDecimal fallback = parseMoneyText(firstText(item, "price", "min_price"));
        String seat = normalizeTrainSeat(firstText(item, "seat_type", "seat", "seat_name"));
        return new SeatPrice(seat, fallback);
    }

    private SeatPrice extractTrainSeatFromBlock(List<String> blockLines) {
        SeatPrice firstAvailable = null;
        for (String line : blockLines) {
            Matcher m = TRAIN_SEAT_PRICE_PATTERN.matcher(line);
            while (m.find()) {
                String rawSeat = m.group(1);
                String tail = m.group(2);
                if (tail.contains("无票") || tail.contains("候补")) {
                    continue;
                }
                // 单行混排多席别时仅截取到下一个席别前，避免把一等座价格误算到二等座上
                String segment = tail.split("二等座|一等座|商务座|硬座|硬卧|软卧|无座", 2)[0];
                if (segment.contains("无票") || segment.contains("候补")) {
                    continue;
                }
                BigDecimal price = parseYuanFirst(segment);
                if (price != null) {
                    String norm = normalizeTrainSeat(rawSeat);
                    if ("SECOND_CLASS".equals(norm)) {
                        return new SeatPrice(norm, price);
                    }
                    if (firstAvailable == null && !"STANDING".equals(norm)) {
                        firstAvailable = new SeatPrice(norm, price);
                    }
                }
            }
        }
        return firstAvailable != null ? firstAvailable : new SeatPrice("SECOND_CLASS", null);
    }

    private static int extractDurationFromText(String header) {
        Matcher m = TRAIN_DURATION_HHMM_PATTERN.matcher(header);
        if (m.find()) {
            return parseDurationMinutes(m.group(1));
        }
        return parseDurationMinutes(header);
    }

    private static String[] extractStationsFromLine(String line, int startIdx) {
        String tail = startIdx < line.length() ? line.substring(startIdx) : "";
        Matcher m = Pattern.compile("([\\u4e00-\\u9fa5]{2,8})\\s*(?:->|→|—|至)\\s*([\\u4e00-\\u9fa5]{2,8})").matcher(tail);
        if (m.find()) {
            return new String[]{m.group(1), m.group(2)};
        }
        return new String[]{"", ""};
    }

    private static String normalizeTrainSeat(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "SECOND_CLASS";
        }
        String text = raw.trim().toUpperCase(Locale.ROOT);
        if (text.contains("无座")) {
            return "STANDING";
        }
        if (text.contains("二等") || text.contains("硬座") || "SECOND_CLASS".equals(text)) {
            return "SECOND_CLASS";
        }
        if (text.contains("一等") || "FIRST_CLASS".equals(text)) {
            return "FIRST_CLASS";
        }
        if (text.contains("商务") || text.contains("特等") || "BUSINESS_CLASS".equals(text)) {
            return "BUSINESS_CLASS";
        }
        if (text.contains("卧") || text.contains("SLEEPER")) {
            return "SLEEPER";
        }
        return text;
    }

    private static String normalizeCabin(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "ECONOMY";
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        if (norm.contains("经济") || "ECONOMY".equals(norm)) {
            return "ECONOMY";
        }
        if (norm.contains("公务") || norm.contains("商务") || "BUSINESS".equals(norm)) {
            return "BUSINESS";
        }
        if (norm.contains("头等") || "FIRST".equals(norm)) {
            return "FIRST";
        }
        return norm;
    }

    private Optional<JsonNode> tryParseJson(String rawText) {
        String trimmed = rawText.trim();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            int objIdx = trimmed.indexOf('{');
            int arrIdx = trimmed.indexOf('[');
            int start = (objIdx >= 0 && arrIdx >= 0) ? Math.min(objIdx, arrIdx) : Math.max(objIdx, arrIdx);
            if (start < 0) {
                return Optional.empty();
            }
            trimmed = trimmed.substring(start);
        }
        try {
            return Optional.of(MAPPER.readTree(trimmed));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private JsonNode findArrayNode(JsonNode root, String... keys) {
        if (root == null) {
            return null;
        }
        if (root.isArray()) {
            return root;
        }
        for (String key : keys) {
            JsonNode child = root.get(key);
            if (child != null && child.isArray()) {
                return child;
            }
        }
        JsonNode data = root.get("data");
        if (data != null && data.isObject()) {
            for (String key : keys) {
                JsonNode nested = data.get(key);
                if (nested != null && nested.isArray()) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null) {
            return "";
        }
        for (String key : keys) {
            JsonNode val = node.get(key);
            if (val != null && !val.isNull() && !val.isContainerNode()) {
                String text = val.asText().trim();
                if (StringUtils.hasText(text)) {
                    return text;
                }
            }
        }
        return "";
    }

    private static Double parseDouble(JsonNode node, String... keys) {
        String text = firstText(node, keys);
        if (!StringUtils.hasText(text)) {
            return null;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal parseYuanFirst(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String cleaned = raw.replace(",", "").replace("，", "");
        Matcher yuanMatcher = MONEY_YUAN_PATTERN.matcher(cleaned);
        if (yuanMatcher.find()) {
            try {
                BigDecimal val = new BigDecimal(yuanMatcher.group(1));
                if (val.compareTo(BigDecimal.ZERO) > 0) {
                    return val;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return parseMoneyText(cleaned);
    }

    private static BigDecimal parseMoneyText(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String cleaned = raw.replace(",", "").replace("，", "");
        Matcher m = MONEY_PATTERN.matcher(cleaned);
        if (!m.find()) {
            return null;
        }
        try {
            BigDecimal val = new BigDecimal(m.group(1));
            return val.compareTo(BigDecimal.ZERO) > 0 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDateTime parseTimeOnDate(String raw, LocalDate baseDate) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String text = raw.trim();
        for (DateTimeFormatter fmt : DATETIME_FORMATTERS) {
            try {
                return LocalDateTime.parse(text, fmt);
            } catch (DateTimeParseException ignored) {
            }
        }
        if (baseDate != null) {
            Matcher m = TIME_HHMM_PATTERN.matcher(text);
            if (m.find()) {
                try {
                    String hhmm = m.group(1);
                    if (hhmm.length() == 4) {
                        hhmm = "0" + hhmm;
                    }
                    return LocalDateTime.of(baseDate, LocalTime.parse(hhmm, DateTimeFormatter.ofPattern("HH:mm")));
                } catch (DateTimeParseException ignored) {
                }
            }
        }
        return null;
    }

    private static LocalDateTime adjustArrival(LocalDateTime depart, LocalDateTime arrive, int durationMinutes) {
        if (depart == null || arrive == null || arrive.isAfter(depart)) {
            return arrive;
        }
        // 仅含 HH:mm 且跨夜到达时向后进一天
        if (durationMinutes > 0) {
            return depart.plusMinutes(durationMinutes);
        }
        return arrive.plusDays(1);
    }

    private static int resolveDuration(LocalDateTime depart, LocalDateTime arrive, int parsedDuration) {
        if (parsedDuration > 0) {
            return parsedDuration;
        }
        if (depart != null && arrive != null && arrive.isAfter(depart)) {
            return (int) ChronoUnit.MINUTES.between(depart, arrive);
        }
        return 0;
    }

    private static int parseDurationMinutes(String raw) {
        if (!StringUtils.hasText(raw)) {
            return 0;
        }
        String text = raw.trim();
        if (text.matches("^\\d+$")) {
            return Integer.parseInt(text);
        }
        if (text.matches("^\\d{1,2}:\\d{2}$")) {
            String[] parts = text.split(":");
            return Integer.parseInt(parts[0]) * 60 + Integer.parseInt(parts[1]);
        }
        Matcher m = DURATION_CN_PATTERN.matcher(text);
        if (m.find() && (m.group(1) != null || m.group(2) != null)) {
            int hours = m.group(1) != null ? Integer.parseInt(m.group(1)) : 0;
            int mins = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
            return hours * 60 + mins;
        }
        return 0;
    }

    static String normalizeCityName(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 2 && trimmed.endsWith("市")) {
            return trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private record SeatPrice(String normalizedSeat, BigDecimal price) {}

    private record MoneyWithCurrency(BigDecimal amount, String currency) {}
}
