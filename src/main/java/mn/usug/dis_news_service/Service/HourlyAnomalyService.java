package mn.usug.dis_news_service.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import mn.usug.dis_news_service.Service.HourlyAnomalyRules.Finding;
import mn.usug.dis_news_service.Service.HourlyAnomalyRules.Pump;
import mn.usug.dis_news_service.Service.HourlyAnomalyRules.Row;
import mn.usug.dis_news_service.Service.HourlyAnomalyRules.Severity;
import mn.usug.dis_news_service.Service.HourlyAnomalyRules.Station;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * «Сэжигтэй үзүүлэлт» — ус хангамжийн станцуудын цагийн бүртгэлийг {@link HourlyAnomalyRules}-аар шалгана.
 * Зөвхөн уншина. Станцын жагсаалт нь «Цагийн хяналт»-тай ижил (menu.parent_id 3, 12, 24, 27).
 * Хариуг (ээлж, хоног)-оор 3 минут кэшилнэ — ERP-ийн хуудас минут тутам асуухад DB-г ачаалахгүй.
 */
@Service
@RequiredArgsConstructor
public class HourlyAnomalyService {

    public static final int MAX_DAYS = 7;
    private static final long CACHE_MS = 3 * 60_000L;
    private static final ZoneId UB = ZoneId.of("Asia/Ulaanbaatar");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final NamedParameterJdbcTemplate jdbc;

    private record Cached(long at, Map<String, Object> body) {}
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private static final String STATIONS_SQL = """
        SELECT m.id AS menu_id, m.name,
               CASE m.parent_id WHEN 3 THEN 'Эх үүсвэр' WHEN 12 THEN 'Дамжуулах' WHEN 24 THEN 'ЖС' WHEN 27 THEN 'Усан сан' ELSE 'Бусад' END AS group_name,
               CASE m.parent_id WHEN 3 THEN 1 WHEN 12 THEN 2 WHEN 24 THEN 3 WHEN 27 THEN 4 ELSE 9 END AS group_ord,
               st.mode, st.pool_details, COALESCE(st.first_well_total, st.wells_number) AS well_total
        FROM dis_news.menu m
        LEFT JOIN dis_news.station st ON st.menu_id = m.id
        WHERE m.parent_id IN (3,12,24,27)
          AND (m.active_flag IS NULL OR m.active_flag = 1)
        ORDER BY group_ord, m.id
        """;

    private static final String ROWS_SQL = """
        SELECT id, menu_id, `date`, `hour`, pipe_fm_1, pipe_fm_7, pipe_fm_8,
               first_pool, second_pool, third_pool, fourth_pool,
               first_working_count, first_pending_count, first_repairing_count,
               temperature_values, pressure_values
        FROM dis_news.hourly_ws_station
        WHERE `date` >= :from AND `date` < :to AND menu_id IN (:ids)
        ORDER BY menu_id, `date`, `hour`, id
        """;

    private static final String PUMPS_SQL = """
        SELECT menu_id, `date`, `hour`, generator_no, status, frequency, e_current,
               pressure, pressure_2, pressure_3, pressure_4,
               temperature, temperature_2, temperature_3, temperature_4, chlorine
        FROM dis_news.hourly_ws_second
        WHERE `date` >= :from AND `date` < :to AND menu_id IN (:ids)
        ORDER BY menu_id, `date`, `hour`, id
        """;

    /** Одоогийн ээлж (07:00-аас өмнө бол өчигдрийнх). */
    public static LocalDate currentShift(LocalDateTime now) {
        return HourlyAnomalyRules.shiftDate(now);
    }

    /**
     * @param to   шалгах сүүлийн ээлж (null бол одоогийн)
     * @param days хэдэн ээлж (1..{@link #MAX_DAYS})
     */
    public Map<String, Object> check(LocalDate to, int days, boolean refresh) {
        LocalDateTime now = LocalDateTime.now(UB);
        if (to == null) to = currentShift(now);
        if (to.isAfter(currentShift(now))) to = currentShift(now);
        days = Math.max(1, Math.min(MAX_DAYS, days));
        LocalDate from = to.minusDays(days - 1L);

        String key = to + "|" + days;
        Cached c = cache.get(key);
        if (!refresh && c != null && System.currentTimeMillis() - c.at() < CACHE_MS) return c.body();

        Map<String, Object> body = compute(from, to, now);
        cache.put(key, new Cached(System.currentTimeMillis(), body));
        if (cache.size() > 50) cache.entrySet().removeIf(e -> System.currentTimeMillis() - e.getValue().at() > CACHE_MS);
        return body;
    }

    private Map<String, Object> compute(LocalDate from, LocalDate to, LocalDateTime now) {
        List<Station> stations = new ArrayList<>();
        jdbc.query(STATIONS_SQL, new MapSqlParameterSource(), (RowCallbackHandler) rs -> {
            stations.add(new Station(rs.getInt("menu_id"), rs.getString("name"), rs.getString("group_name"),
                    rs.getString("mode"), poolCaps(rs.getString("pool_details")), intOrNull(rs, "well_total")));
        });

        List<Finding> findings = new ArrayList<>();
        int checked = 0;
        if (!stations.isEmpty()) {
            List<Integer> ids = stations.stream().map(Station::menuId).toList();
            // суурь эхэлснээс — шалгах сүүлийн ээлжийн дуусах (to+1 өдрийн 07:00) хүртэл; date багана нь өдөр
            var params = new MapSqlParameterSource()
                    .addValue("from", Timestamp.valueOf(from.minusDays(HourlyAnomalyRules.BASELINE_DAYS + 1L).atStartOfDay()))
                    .addValue("to", Timestamp.valueOf(to.plusDays(2).atStartOfDay()))
                    .addValue("ids", ids);

            Map<Integer, List<Row>> rows = new HashMap<>();
            jdbc.query(ROWS_SQL, params, (RowCallbackHandler) rs -> {
                LocalDateTime at = at(rs);
                if (at == null) return;
                Integer[] pools = { intOrNull(rs, "first_pool"), intOrNull(rs, "second_pool"), intOrNull(rs, "third_pool"), intOrNull(rs, "fourth_pool") };
                rows.computeIfAbsent(rs.getInt("menu_id"), k -> new ArrayList<>()).add(new Row(at,
                        intOrNull(rs, "pipe_fm_1"), intOrNull(rs, "pipe_fm_7"), intOrNull(rs, "pipe_fm_8"), pools,
                        intOrNull(rs, "first_working_count"), intOrNull(rs, "first_pending_count"), intOrNull(rs, "first_repairing_count"),
                        rs.getString("temperature_values"), rs.getString("pressure_values")));
            });

            Map<Integer, List<Pump>> pumps = new HashMap<>();
            jdbc.query(PUMPS_SQL, params, (RowCallbackHandler) rs -> {
                LocalDateTime at = at(rs);
                if (at == null) return;
                Map<String, Double> m = new HashMap<>();
                put(m, "frequency", rs, "frequency");
                put(m, "current", rs, "e_current");
                put(m, "pressure", rs, "pressure");
                put(m, "pressure2", rs, "pressure_2");
                put(m, "pressure3", rs, "pressure_3");
                put(m, "pressure4", rs, "pressure_4");
                put(m, "temperature", rs, "temperature");
                put(m, "temperature2", rs, "temperature_2");
                put(m, "temperature3", rs, "temperature_3");
                put(m, "temperature4", rs, "temperature_4");
                put(m, "chlorine", rs, "chlorine");
                Integer gen = intOrNull(rs, "generator_no"), status = intOrNull(rs, "status");
                pumps.computeIfAbsent(rs.getInt("menu_id"), k -> new ArrayList<>())
                        .add(new Pump(at, gen == null ? 0 : gen, status == null ? 0 : status, m));
            });

            for (Station st : stations) {
                List<Row> r = rows.getOrDefault(st.menuId(), List.of());
                if (r.isEmpty()) continue;
                checked++;
                findings.addAll(HourlyAnomalyRules.detect(st, r, pumps.getOrDefault(st.menuId(), List.of()), from, to, now));
            }
        }

        Map<String, Integer> bySeverity = new LinkedHashMap<>();
        for (Severity s : Severity.values()) bySeverity.put(s.name(), 0);
        Map<String, Integer> byKind = new TreeMap<>();
        for (Finding f : findings) {
            bySeverity.merge(f.severity().name(), 1, Integer::sum);
            byKind.merge(f.kind(), 1, Integer::sum);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("from", from.toString());
        body.put("to", to.toString());
        body.put("baselineDays", HourlyAnomalyRules.BASELINE_DAYS);
        body.put("generatedAt", now.withNano(0).toString());
        body.put("stationCount", stations.size());
        body.put("checkedStations", checked);
        body.put("bySeverity", bySeverity);
        body.put("byKind", byKind);
        body.put("kinds", HourlyAnomalyRules.KINDS);
        body.put("findings", findings);
        return body;
    }

    // ─── туслах ───

    private static LocalDateTime at(ResultSet rs) throws SQLException {
        Timestamp d = rs.getTimestamp("date");
        Integer h = intOrNull(rs, "hour");
        if (d == null || h == null || h < 0 || h > 23) return null;
        return d.toLocalDateTime().toLocalDate().atTime(h, 0);
    }

    private static Integer intOrNull(ResultSet rs, String col) throws SQLException {
        Object v = rs.getObject(col);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try { return (int) Math.round(Double.parseDouble(v.toString().trim())); } catch (NumberFormatException e) { return null; }
    }

    private static void put(Map<String, Double> m, String key, ResultSet rs, String col) throws SQLException {
        Object v = rs.getObject(col);
        if (v instanceof Number n) m.put(key, n.doubleValue());
    }

    /** station.pool_details JSON «[{name, capacity, height}, …]» → №1..№4 багтаамж (м³). */
    static Double[] poolCaps(String json) {
        Double[] caps = new Double[4];
        if (json == null || json.isBlank()) return caps;
        try {
            JsonNode arr = JSON.readTree(json);
            if (!arr.isArray()) return caps;
            for (int i = 0; i < 4 && i < arr.size(); i++) {
                JsonNode c = arr.get(i).get("capacity");
                if (c != null && !c.isNull()) {
                    double v = c.isNumber() ? c.asDouble() : parse(c.asText());
                    if (v > 0) caps[i] = v;
                }
            }
        } catch (Exception ignore) { }
        return caps;
    }

    private static double parse(String s) {
        try { return Double.parseDouble(s.trim().replace(',', '.')); } catch (Exception e) { return 0; }
    }
}
