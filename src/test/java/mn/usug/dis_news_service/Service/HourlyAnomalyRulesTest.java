package mn.usug.dis_news_service.Service;

import mn.usug.dis_news_service.Service.HourlyAnomalyRules.*;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class HourlyAnomalyRulesTest {

    static final LocalDate DAY = LocalDate.of(2026, 12, 2);
    static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 3, 9, 30);
    static final Station ST = new Station(5, "Төв", "Эх үүсвэр", "full", new Double[]{1000.0, null, null, null}, 10);

    /** 28 хоног + шалгах ээлж: цаг бүр FM-1 +100 м³ (бага зэрэг хэлбэлзэлтэй), сан 500, худаг 6+2+1. */
    static List<Row> normalRows(LocalDate lastShift) {
        List<Row> rows = new ArrayList<>();
        LocalDateTime t = HourlyAnomalyRules.shiftStart(lastShift.minusDays(HourlyAnomalyRules.BASELINE_DAYS));
        LocalDateTime end = HourlyAnomalyRules.shiftStart(lastShift.plusDays(1));
        int fm = 100_000, i = 0;
        while (t.isBefore(end)) {
            fm += 95 + (i++ % 3) * 5;
            rows.add(row(t, fm, 500));
            t = t.plusHours(1);
        }
        return rows;
    }

    static Row row(LocalDateTime at, Integer fm1, Integer pool) {
        return new Row(at, fm1, null, null, new Integer[]{pool, null, null, null}, 6, 2, 1, null, null);
    }

    static List<Finding> run(List<Row> rows, List<Pump> pumps) {
        return HourlyAnomalyRules.detect(ST, rows, pumps, DAY, DAY, NOW);
    }

    static Row with(Row r, Integer fm1, Integer pool) {
        return new Row(r.at(), fm1, r.fm7(), r.fm8(), new Integer[]{pool, null, null, null},
                r.wellWorking(), r.wellPending(), r.wellRepairing(), r.temperatureValues(), r.pressureValues());
    }

    static int idx(List<Row> rows, LocalDateTime at) {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).at().equals(at)) return i;
        throw new AssertionError("no row " + at);
    }

    @Test void cleanDataHasNoFindings() {
        assertEquals(List.of(), run(normalRows(DAY), List.of()));
    }

    @Test void extraDigitInMeterIsHighSpike() {
        List<Row> rows = normalRows(DAY);
        int i = idx(rows, DAY.atTime(12, 0));
        Row r = rows.get(i);
        int prev = rows.get(i - 1).fm1();
        // 13:00 дахь заалтыг буцааж ердийн түвшинд нь бичнэ — зөвхөн 12:00 буруу
        rows.set(i, with(r, prev + 1000, 500));
        List<Finding> f = run(rows, List.of());
        Finding spike = f.stream().filter(x -> x.kind().equals("FM_SPIKE")).findFirst().orElseThrow();
        assertEquals(Severity.HIGH, spike.severity());
        assertEquals(DAY.atTime(12, 0), spike.at());
        // дараагийн заалт буурсан харагдана
        assertTrue(f.stream().anyMatch(x -> x.kind().equals("FM_BACKWARD") && x.at().equals(DAY.atTime(13, 0))));
    }

    @Test void meterGoingBackwardsIsFlagged() {
        List<Row> rows = normalRows(DAY);
        int i = idx(rows, DAY.atTime(15, 0));
        rows.set(i, with(rows.get(i), rows.get(i - 1).fm1() - 50, 500));
        assertTrue(run(rows, List.of()).stream().anyMatch(x -> x.kind().equals("FM_BACKWARD") && x.severity() == Severity.HIGH));
    }

    @Test void stuckMeterIsFlagged() {
        List<Row> rows = normalRows(DAY);
        int i = idx(rows, DAY.atTime(9, 0));
        int v = rows.get(i).fm1();
        for (int k = 1; k <= 4; k++) rows.set(i + k, with(rows.get(i + k), v, 500));
        assertTrue(run(rows, List.of()).stream().anyMatch(x -> x.kind().equals("FM_STUCK")));
    }

    @Test void baselineIssuesAreNotReported() {
        List<Row> rows = normalRows(DAY);
        int i = idx(rows, DAY.minusDays(5).atTime(12, 0));
        rows.set(i, with(rows.get(i), rows.get(i - 1).fm1() - 10, 500));
        assertEquals(List.of(), run(rows, List.of()));
    }

    @Test void poolOverCapacityAndJump() {
        List<Row> rows = normalRows(DAY);
        int i = idx(rows, DAY.atTime(10, 0));
        rows.set(i, with(rows.get(i), rows.get(i).fm1(), 1500));
        List<Finding> f = run(rows, List.of());
        assertTrue(f.stream().anyMatch(x -> x.kind().equals("POOL_OVER")));
        assertTrue(f.stream().anyMatch(x -> x.kind().equals("POOL_JUMP")));
    }

    @Test void wellCountAboveTotal() {
        List<Row> rows = normalRows(DAY);
        int i = idx(rows, DAY.atTime(8, 0));
        Row r = rows.get(i);
        rows.set(i, new Row(r.at(), r.fm1(), null, null, r.pools(), 9, 2, 1, null, null));
        assertTrue(run(rows, List.of()).stream().anyMatch(x -> x.kind().equals("WELL_COUNT")));
    }

    @Test void missingHoursAndFutureHoursIgnored() {
        List<Row> rows = normalRows(DAY);
        rows.removeIf(r -> !r.at().isBefore(DAY.atTime(14, 0)) && r.at().isBefore(DAY.atTime(18, 0)));
        List<Finding> f = run(rows, List.of());
        assertEquals(1, f.stream().filter(x -> x.kind().equals("MISSING_HOURS")).count());
        // одоогийн ээлж (12/03 07:00–) — 09:30 байхад 07:00 л хугацаа нь өнгөрсөн, бусад нь ирээдүй
        List<Finding> today = HourlyAnomalyRules.detect(ST, normalRows(DAY), List.of(), DAY.plusDays(1), DAY.plusDays(1), NOW);
        assertTrue(today.stream().noneMatch(x -> x.kind().equals("MISSING_HOURS") || x.kind().equals("STATION_SILENT")));
    }

    @Test void silentStation() {
        List<Row> rows = normalRows(DAY.minusDays(1));
        List<Finding> f = run(rows, List.of());
        assertTrue(f.stream().anyMatch(x -> x.kind().equals("STATION_SILENT") && x.severity() == Severity.HIGH));
    }

    @Test void pumpRules() {
        List<Pump> pumps = new ArrayList<>();
        LocalDateTime t = HourlyAnomalyRules.shiftStart(DAY.minusDays(HourlyAnomalyRules.BASELINE_DAYS));
        int i = 0;
        while (t.isBefore(DAY.atTime(7, 0))) {
            pumps.add(new Pump(t, 1, 1, Map.of("frequency", 48.0 + (i % 3) * 0.5, "current", 120.0 + (i % 5))));
            t = t.plusHours(1);
            i++;
        }
        pumps.add(new Pump(DAY.atTime(9, 0), 1, 1, Map.of("frequency", 48.5, "current", 480.0)));   // 4 дахин их гүйдэл
        pumps.add(new Pump(DAY.atTime(10, 0), 1, 3, Map.of("frequency", 0.0, "current", 115.0)));    // засварт атлаа гүйдэлтэй
        pumps.add(new Pump(DAY.atTime(11, 0), 1, 1, Map.of("frequency", 0.0, "current", 0.0)));      // ажиллаж байгаа атлаа 0
        pumps.add(new Pump(DAY.atTime(12, 0), 1, 1, Map.of("frequency", 480.0, "current", 121.0)));  // 48.0-ийн оронд
        List<Finding> f = run(normalRows(DAY), pumps);
        assertTrue(f.stream().anyMatch(x -> x.kind().equals("PUMP_OUTLIER") && x.at().getHour() == 9));
        assertTrue(f.stream().anyMatch(x -> x.kind().equals("PUMP_IDLE_POWERED")));
        assertTrue(f.stream().anyMatch(x -> x.kind().equals("PUMP_RUNNING_ZERO")));
        assertTrue(f.stream().anyMatch(x -> x.kind().equals("PUMP_IMPOSSIBLE") && x.at().getHour() == 12));
        // хэвийн утга (48.5 Гц, 120 А) мэдээлэгдэхгүй
        assertTrue(f.stream().noneMatch(x -> x.at().getHour() == 9 && x.metric().contains("Давтамж")));
    }

    @Test void sensorJsonOutlier() {
        List<Row> rows = new ArrayList<>();
        for (Row r : normalRows(DAY)) {
            double p = r.at().isBefore(DAY.atTime(7, 0)) ? 4.0 + (r.at().getHour() % 3) * 0.1 : 4.1;
            if (r.at().equals(DAY.atTime(16, 0))) p = 41;
            rows.add(new Row(r.at(), r.fm1(), null, null, r.pools(), 6, 2, 1, null,
                    "[{\"name\":\"Гаргалгаа\",\"value\":\"" + p + "\"}]"));
        }
        List<Finding> f = run(rows, List.of());
        assertEquals(1, f.size(), f.toString());
        assertEquals("SENSOR_OUTLIER", f.get(0).kind());
    }

    @Test void robustStatsIgnoreSingleBadValue() {
        var b = HourlyAnomalyRules.robust(List.of(10.0, 11.0, 9.0, 10.0, 10.5, 9.5, 1000.0));
        assertEquals(10.0, b.median(), 1e-9);
        assertTrue(b.scale() < 2);
        assertTrue(HourlyAnomalyRules.parseValues("[{\"name\":\"A\",\"value\":\"3,5\"},{\"name\":\"B\",\"value\":\"\"}]").get("A") == 3.5);
        assertEquals(LocalDate.of(2026, 12, 1), HourlyAnomalyRules.shiftDate(LocalDateTime.of(2026, 12, 2, 6, 0)));
        assertEquals(1000.0, HourlyAnomalyService.poolCaps("[{\"name\":\"1\",\"capacity\":1000,\"height\":5}]")[0]);
    }
}
