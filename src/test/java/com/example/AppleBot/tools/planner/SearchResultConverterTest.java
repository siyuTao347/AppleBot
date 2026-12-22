package com.example.AppleBot.tools.planner;

import com.example.AppleBot.tools.planner.model.HotelCandidate;
import com.example.AppleBot.tools.planner.model.TransportCandidate;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SearchResultConverterTest {

    private final SearchResultConverter converter = new SearchResultConverter();
    private final LocalDate travelDate = LocalDate.of(2026, 12, 25);

    @Test
    @DisplayName("12306 解析支持 JSON 样本与跨夜时间进位，同时兼容纯文本兜底")
    void parseTrainTickets_jsonOvernightAndTextFallback() throws IOException {
        String json = loadFixture("planner/train_tickets_sample.json");
        List<TransportCandidate> trains = converter.parseTrainTickets(json, travelDate, "get-tickets");

        assertEquals(2, trains.size());
        assertEquals("G1", trains.get(0).code());
        assertEquals("SECOND_CLASS", trains.get(0).seatOrCabin());
        assertEquals(new BigDecimal("662"), trains.get(0).priceCny());
        assertEquals(268, trains.get(0).durationMinutes());

        // 跨夜动车 D701：21:15 出发、次日 09:20 到达
        assertEquals(LocalDateTime.of(2026, 12, 26, 9, 20), trains.get(1).arriveTime());
        assertEquals(new BigDecimal("465"), trains.get(1).priceCny());

        String textPayload = """
                车次|出发站 -> 到达站|出发时间 -> 到达时间|历时
                G531 北京南(telecode:VNP) -> 上海虹桥(telecode:AOH) 06:08 -> 12:04 历时：05:56
                - 商务座: 剩余2张票 1744元
                - 一等座: 无票 836元
                - 二等座: 无票 498元
                - 无座: 无票 498元
                G547 北京南(telecode:VNP) -> 上海虹桥(telecode:AOH) 06:18 -> 12:11 历时：05:53
                - 商务座: 剩余1张票 1870元
                - 一等座: 有票 883元
                - 二等座: 有票 525元
                - 无座: 无票 525元
                G21 北京南->上海虹桥 08:00 - 12:28 历时4小时28分 二等座: 662元 一等座: 1060元
                """;
        List<TransportCandidate> textTrains = converter.parseTrainTickets(textPayload, travelDate, "get-tickets");
        assertEquals(3, textTrains.size());
        assertEquals("G531", textTrains.get(0).code());
        assertEquals("BUSINESS_CLASS", textTrains.get(0).seatOrCabin());
        assertEquals(new BigDecimal("1744"), textTrains.get(0).priceCny());
        assertEquals("G547", textTrains.get(1).code());
        assertEquals("北京南", textTrains.get(1).departHub());
        assertEquals("上海虹桥", textTrains.get(1).arriveHub());
        assertEquals("SECOND_CLASS", textTrains.get(1).seatOrCabin());
        assertEquals(new BigDecimal("525"), textTrains.get(1).priceCny());
        assertEquals(353, textTrains.get(1).durationMinutes());
        assertEquals("G21", textTrains.get(2).code());
        assertEquals(new BigDecimal("662"), textTrains.get(2).priceCny());
    }

    @Test
    @DisplayName("机票解析支持多段 legs 拼接、跨夜校正，并对非 CNY 外币保留币种而不擅自换算")
    void parseFlights_handlesLegsOvernightAndForeignCurrency() throws IOException {
        String json = loadFixture("planner/flight_search_sample.json");
        List<TransportCandidate> flights = converter.parseFlights(json, travelDate, "search_flights");

        assertEquals(3, flights.size());
        assertEquals("MU5101", flights.get(0).code());
        assertEquals(new BigDecimal("980"), flights.get(0).priceCny());

        // 跨夜航班 22:50 -> 次日 01:10
        assertEquals("CA1501", flights.get(1).code());
        assertEquals(LocalDateTime.of(2026, 12, 26, 1, 10), flights.get(1).arriveTime());
        assertEquals(140, flights.get(1).durationMinutes());
        assertEquals(new BigDecimal("860"), flights.get(1).priceCny());

        // 外币报价不得强行折算为 CNY
        assertEquals("USD", flights.get(2).originalCurrency());
        assertNull(flights.get(2).priceCny());
    }

    @Test
    @DisplayName("酒店解析区分 LIST_ESTIMATE 与 ROOM_EXACT，过滤外币并识别 429 软错误")
    void parseHotels_precisionModesAndSoftError() throws IOException {
        String json = loadFixture("planner/stays_search_sample.json");
        List<HotelCandidate> hotels = converter.parseHotels(json, 2, "search_hotels");

        assertEquals(2, hotels.size());
        assertEquals("LIST_ESTIMATE", hotels.get(0).pricePrecision());
        assertEquals(new BigDecimal("580"), hotels.get(0).nightlyPriceCny());
        assertEquals(new BigDecimal("1160"), hotels.get(0).totalPriceCny());

        assertEquals("ROOM_EXACT", hotels.get(1).pricePrecision());
        assertEquals(new BigDecimal("1180"), hotels.get(1).nightlyPriceCny());
        assertEquals(new BigDecimal("2360"), hotels.get(1).totalPriceCny());

        String rateLimitJson = "{\"success\":false,\"error\":\"TransientBatchExecuteError: HTTP 429 from endpoint\"}";
        assertTrue(converter.parseHotels(rateLimitJson, 2, "search_hotels").isEmpty());

        Map<String, String> codes = converter.parseCityStationCodes("{\"北京\":\"BJP\",\"绵阳市\":\"MYW\"}");
        assertEquals("BJP", codes.get("北京"));
        assertEquals("MYW", codes.get("绵阳"));

        String extracted = converter.extractText(new McpSchema.CallToolResult(
                List.of(new McpSchema.TextContent("hello")), false));
        assertEquals("hello", extracted);
    }

    private String loadFixture(String path) throws IOException {
        return new String(new ClassPathResource(path).getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
}
