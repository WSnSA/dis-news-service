package mn.usug.dis_news_service.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;

/**
 * «Сэжигтэй үзүүлэлт» — ус хангамжийн цагийн бүртгэл (hourly_ws_station, hourly_ws_second) дээрх
 * гажиг илрүүлэх цэвэр (DB-гүй) дүрэм. Тест {@code HourlyAnomalyRulesTest}.
 *
 * <p>Хоёр төрлийн шалгалт:</p>
 * <ul>
 *   <li><b>Тодорхой дүрэм</b> — тоолуурын заалт буурсан, усан сан багтаамжаасаа их, худгийн тоо нийт тооноос их,
 *       зогссон насос гүйдэлтэй, ажиллаж буй насосны давтамж/гүйдэл 0, бүртгэл ороогүй.</li>
 *   <li><b>Статистик</b> — тухайн станцын өмнөх {@link #BASELINE_DAYS} хоногийн ижил үзүүлэлттэй харьцуулна:
 *       медиан ба MAD (median absolute deviation)-аар robust z оноо. Нэг удаагийн алдаатай утга дунджийг
 *       хазайлгадаггүй тул энгийн дундаж/стандарт хазайлтаас найдвартай. Хуурамч дохио багасгахын тулд
 *       z ≥ {@link #Z_MEDIUM} БА медианаас {@link #MIN_REL_DEV}-аас их зөрсөн, суурь ≥ {@link #MIN_BASELINE} утгатай үед л.</li>
 * </ul>
 * Ээлж: D өдрийн 07:00 – D+1 өдрийн 06:59 (dis-news-service-ийн бусад тооцоотой ижил).
 */
public final class HourlyAnomalyRules {

    private HourlyAnomalyRules() {}

    public static final int BASELINE_DAYS = 28;
    public static final int SHIFT_START_HOUR = 7;
    public static final int MIN_BASELINE = 12;
    public static final double Z_MEDIUM = 5.0;
    public static final double Z_HIGH = 8.0;
    public static final double MIN_REL_DEV = 0.30;
    /** Хоёр FM заалтын хооронд ийм олон цагаас их бол хурдыг харьцуулахгүй (хооронд нь юу болсон нь тодорхойгүй). */
    public static final int MAX_FM_GAP_HOURS = 6;
    /** Усан сан багтаамжаас ийм хувиар их бол алдаа (хэмжилтийн бага зөрүүг тооцохгүй). */
    public static final double POOL_OVER_TOLERANCE = 1.05;
    /** Нэг цагт багтаамжийн ийм хувиас их өөрчлөгдвөл огцом өөрчлөлт. */
    public static final double POOL_JUMP_SHARE = 0.35;
    /** Цагийн бүртгэлийн хугацаа — HH:10 хүртэл (frontend REPORT_DEADLINE_MIN-тэй ижил). */
    public static final int REPORT_DEADLINE_MIN = 10;
    public static final int MISSING_RUN_MIN = 3;
    public static final double MAX_FREQUENCY_HZ = 60;

    private static final ObjectMapper JSON = new ObjectMapper();

    // ─────────────────────────── өгөгдлийн загвар ───────────────────────────

    public record Station(int menuId, String name, String group, String mode, Double[] poolCaps, Integer wellTotal) {
        boolean transmission() { return "transmission".equalsIgnoreCase(mode); }
    }

    /** hourly_ws_station-ийн нэг мөр. pools — №1..№4 (м³). */
    public record Row(LocalDateTime at, Integer fm1, Integer fm7, Integer fm8, Integer[] pools,
                      Integer wellWorking, Integer wellPending, Integer wellRepairing,
                      String temperatureValues, String pressureValues) {}

    /** hourly_ws_second-ийн нэг мөр. gen=0, status=0 бол станцын нийтлэг мөр (даралт, хлор). */
    public record Pump(LocalDateTime at, int gen, int status, Map<String, Double> m) {}

    public enum Severity { HIGH, MEDIUM, LOW }

    public record Finding(int menuId, String station, String group, LocalDate shiftDate, LocalDateTime at,
                          String kind, Severity severity, String metric, Double value, Double expected,
                          Double low, Double high, Double score, String message) {}

    /** Хэрэглэгчид харуулах төрлийн нэр — frontend шүүлтэд ч. */
    public static final Map<String, String> KINDS = Map.ofEntries(
            Map.entry("FM_BACKWARD", "Тоолуурын заалт буурсан"),
            Map.entry("FM_SPIKE", "Урсгал хэт өндөр"),
            Map.entry("FM_DROP", "Урсгал хэт бага"),
            Map.entry("FM_STUCK", "Тоолуур хөдлөөгүй"),
            Map.entry("POOL_OVER", "Усан сан багтаамжаас их"),
            Map.entry("POOL_NEGATIVE", "Сөрөг утга"),
            Map.entry("POOL_JUMP", "Усан сан огцом өөрчлөгдсөн"),
            Map.entry("WELL_COUNT", "Худгийн тоо зөрсөн"),
            Map.entry("SENSOR_OUTLIER", "Мэдрэгчийн утга хэвийн бус"),
            Map.entry("PUMP_IDLE_POWERED", "Зогссон насос гүйдэлтэй"),
            Map.entry("PUMP_RUNNING_ZERO", "Ажиллаж буй насос 0 заалттай"),
            Map.entry("PUMP_OUTLIER", "Насосны үзүүлэлт хэвийн бус"),
            Map.entry("PUMP_IMPOSSIBLE", "Боломжгүй утга"),
            Map.entry("STATION_SILENT", "Бүртгэл огт ороогүй"),
            Map.entry("MISSING_HOURS", "Цагийн бүртгэл орхигдсон")
    );

    /** Насосны мөрийн үзүүлэлтүүд — түлхүүр → харуулах нэр. */
    public static final LinkedHashMap<String, String> PUMP_METRICS = new LinkedHashMap<>();
    static {
        PUMP_METRICS.put("frequency", "Давтамж (Гц)");
        PUMP_METRICS.put("current", "Гүйдэл (А)");
        PUMP_METRICS.put("pressure", "Даралт");
        PUMP_METRICS.put("pressure2", "Даралт 2");
        PUMP_METRICS.put("pressure3", "Даралт 3");
        PUMP_METRICS.put("pressure4", "Даралт 4");
        PUMP_METRICS.put("temperature", "Температур");
        PUMP_METRICS.put("temperature2", "Температур 2");
        PUMP_METRICS.put("temperature3", "Температур 3");
        PUMP_METRICS.put("temperature4", "Температур 4");
        PUMP_METRICS.put("chlorine", "Хлор (мг/л)");
    }

    // ─────────────────────────── статистик ───────────────────────────

    /** Медиан ба robust масштаб (MAD×1.4826; 0 бол дундаж абсолют хазайлт×1.2533). */
    public record Robust(int n, double median, double scale) {
        public double z(double x) { return scale > 0 ? Math.abs(x - median) / scale : (x == median ? 0 : Double.POSITIVE_INFINITY); }
        public double relDev(double x) { return Math.abs(x - median) / Math.max(Math.abs(median), 1e-9); }
    }

    public static Robust robust(List<Double> xs) {
        if (xs == null || xs.isEmpty()) return new Robust(0, 0, 0);
        double[] a = xs.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double med = median(a);
        double[] dev = Arrays.stream(a).map(v -> Math.abs(v - med)).sorted().toArray();
        double scale = median(dev) * 1.4826;
        if (scale == 0) scale = Arrays.stream(dev).average().orElse(0) * 1.2533;
        return new Robust(a.length, med, scale);
    }

    private static double median(double[] sorted) {
        int n = sorted.length;
        return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;
    }

    /** Статистик шалгуурыг давсан эсэх → severity (эсвэл null). */
    static Severity outlier(Robust b, double x) {
        if (b.n() < MIN_BASELINE) return null;
        if (Math.abs(b.median()) < 1e-9) return null; // суурь нь ихэвчлэн 0 — хувиар харьцуулах утгагүй
        if (b.relDev(x) < MIN_REL_DEV) return null;
        double z = b.z(x);
        if (z >= Z_HIGH) return Severity.HIGH;
        if (z >= Z_MEDIUM) return Severity.MEDIUM;
        return null;
    }

    // ─────────────────────────── ээлж ───────────────────────────

    public static LocalDate shiftDate(LocalDateTime at) {
        return at.getHour() >= SHIFT_START_HOUR ? at.toLocalDate() : at.toLocalDate().minusDays(1);
    }

    public static LocalDateTime shiftStart(LocalDate d) {
        return d.atTime(SHIFT_START_HOUR, 0);
    }

    // ─────────────────────────── үндсэн шалгалт ───────────────────────────

    /**
     * @param rows  станцын мөрүүд — суурь (from-оос {@link #BASELINE_DAYS} хоногийн өмнөөс) + шалгах хугацаа
     * @param pumps станцын насосны мөрүүд — ижил хугацаа
     * @param from  шалгах эхний ээлж
     * @param to    шалгах сүүлийн ээлж (оролцоно)
     * @param now   одоогийн цаг (УБ) — болоогүй цагийг «орхигдсон» гэж тооцохгүй
     */
    public static List<Finding> detect(Station st, List<Row> rows, List<Pump> pumps,
                                       LocalDate from, LocalDate to, LocalDateTime now) {
        LocalDateTime winStart = shiftStart(from);
        LocalDateTime winEnd = shiftStart(to.plusDays(1));
        Ctx c = new Ctx(st, winStart, winEnd, now);

        List<Row> sorted = dedupe(rows);
        checkFm(c, sorted, Row::fm1, "FM-1");
        checkFm(c, sorted, Row::fm7, st.transmission() ? "FM-2" : "FM-7");
        checkFm(c, sorted, Row::fm8, "FM-8");
        checkPools(c, sorted);
        checkWells(c, sorted);
        checkSensors(c, sorted, Row::pressureValues, "Даралт");
        checkSensors(c, sorted, Row::temperatureValues, "Температур");
        checkPumps(c, pumps == null ? List.of() : pumps);
        checkCoverage(c, sorted, from, to);

        c.out.sort(Comparator.comparing(Finding::severity).thenComparing(Finding::at, Comparator.reverseOrder()));
        return c.out;
    }

    private static final class Ctx {
        final Station st;
        final LocalDateTime winStart, winEnd, now;
        final List<Finding> out = new ArrayList<>();

        Ctx(Station st, LocalDateTime winStart, LocalDateTime winEnd, LocalDateTime now) {
            this.st = st; this.winStart = winStart; this.winEnd = winEnd; this.now = now;
        }

        boolean inWindow(LocalDateTime at) { return !at.isBefore(winStart) && at.isBefore(winEnd); }
        boolean inBaseline(LocalDateTime at) { return at.isBefore(winStart) && !at.isBefore(winStart.minusDays(BASELINE_DAYS)); }

        void add(LocalDateTime at, String kind, Severity sev, String metric, Double value, Robust b, String message) {
            Double exp = b != null && b.n() > 0 ? round(b.median()) : null;
            Double lo = b != null && b.n() >= MIN_BASELINE ? round(b.median() - Z_MEDIUM * b.scale()) : null;
            Double hi = b != null && b.n() >= MIN_BASELINE ? round(b.median() + Z_MEDIUM * b.scale()) : null;
            Double score = b != null && value != null && b.n() >= MIN_BASELINE && Double.isFinite(b.z(value)) ? round(b.z(value)) : null;
            out.add(new Finding(st.menuId(), st.name(), st.group(), shiftDate(at), at, kind, sev, metric,
                    value == null ? null : round(value), exp, lo, hi, score, message));
        }
    }

    /** Нэг цагт олон мөр бол хамгийн сүүлийнхийг (жагсаалтын дарааллаар) үлдээнэ. */
    static List<Row> dedupe(List<Row> rows) {
        TreeMap<LocalDateTime, Row> m = new TreeMap<>();
        for (Row r : rows) if (r != null && r.at() != null) m.put(r.at(), r);
        return new ArrayList<>(m.values());
    }

    // ─── FM тоолуур ───

    private static void checkFm(Ctx c, List<Row> rows, Function<Row, Integer> get, String label) {
        record Pt(LocalDateTime at, int v) {}
        List<Pt> pts = new ArrayList<>();
        for (Row r : rows) {
            Integer v = get.apply(r);
            if (v != null && v > 0) pts.add(new Pt(r.at(), v));
        }
        if (pts.size() < 2) return;

        List<Double> baseRates = new ArrayList<>();
        record Step(Pt prev, Pt cur, long hours, double rate) {}
        List<Step> window = new ArrayList<>();
        for (int i = 1; i < pts.size(); i++) {
            Pt p = pts.get(i - 1), q = pts.get(i);
            long h = Math.max(1, Duration.between(p.at(), q.at()).toHours());
            if (q.v() < p.v()) {
                if (c.inWindow(q.at())) {
                    c.add(q.at(), "FM_BACKWARD", Severity.HIGH, label, (double) q.v(), null,
                            label + " заалт " + fmt(p.v()) + " → " + fmt(q.v()) + " болж буурсан (" + hm(p.at()) + " → " + hm(q.at())
                                    + "). Тоолуур өсөн нэмэгддэг тул заалт буруу бичигдсэн, эсвэл тоолуур солигдсон байж болзошгүй.");
                }
                continue;
            }
            if (h > MAX_FM_GAP_HOURS) continue;
            double rate = (q.v() - p.v()) / (double) h;
            if (c.inBaseline(q.at())) baseRates.add(rate);
            else if (c.inWindow(q.at())) window.add(new Step(p, q, h, rate));
        }
        Robust b = robust(baseRates);

        for (Step s : window) {
            if (b.n() >= MIN_BASELINE && b.median() > 0 && s.rate() >= 9 * b.median() && s.rate() - b.median() > 3 * b.scale()) {
                c.add(s.cur().at(), "FM_SPIKE", Severity.HIGH, label + " (м³/ц)", s.rate(), b,
                        label + " цагийн урсгал " + fmt(s.rate()) + " м³ — ердийнхөөсөө (" + fmt(b.median()) + " м³) "
                                + Math.round(s.rate() / b.median()) + " дахин их. Заалтад нэг орон илүү бичигдсэн байж болзошгүй ("
                                + fmt(s.prev().v()) + " → " + fmt(s.cur().v()) + ").");
                continue;
            }
            Severity sev = outlier(b, s.rate());
            if (sev == null) continue;
            boolean up = s.rate() > b.median();
            c.add(s.cur().at(), up ? "FM_SPIKE" : "FM_DROP", sev, label + " (м³/ц)", s.rate(), b,
                    label + " цагийн урсгал " + fmt(s.rate()) + " м³ — сүүлийн " + BASELINE_DAYS + " хоногийн ердийн утга "
                            + fmt(b.median()) + " м³-ээс " + Math.round(b.relDev(s.rate()) * 100) + "% " + (up ? "их" : "бага")
                            + " (" + fmt(s.prev().v()) + " → " + fmt(s.cur().v()) + (s.hours() > 1 ? ", " + s.hours() + " цагт" : "") + ").");
        }

        // Тоолуур хөдлөөгүй: ердийн урсгалтай станцад 3+ дараалсан заалт яг ижил (≥3 цаг)
        if (b.n() >= MIN_BASELINE && b.median() > 0) {
            int i = 0;
            while (i < pts.size()) {
                int j = i;
                while (j + 1 < pts.size() && pts.get(j + 1).v() == pts.get(i).v()) j++;
                Pt first = pts.get(i), last = pts.get(j);
                long hours = Duration.between(first.at(), last.at()).toHours();
                if (j - i + 1 >= 3 && hours >= 3 && c.inWindow(last.at())) {
                    c.add(last.at(), "FM_STUCK", Severity.MEDIUM, label, (double) last.v(), null,
                            label + " заалт " + hm(first.at()) + "–" + hm(last.at()) + " хооронд " + (j - i + 1) + " удаа яг "
                                    + fmt(last.v()) + " хэвээр. Ердийн урсгал цагт ~" + fmt(b.median())
                                    + " м³ тул тоолуур зогссон, эсвэл өмнөх заалтыг хуулж бичсэн байж болзошгүй.");
                }
                i = j + 1;
            }
        }
    }

    // ─── Усан сан ───

    private static void checkPools(Ctx c, List<Row> rows) {
        for (int k = 0; k < 4; k++) {
            final int idx = k;
            String label = "Усан сан №" + (k + 1);
            Double cap = c.st.poolCaps() != null && c.st.poolCaps().length > k ? c.st.poolCaps()[k] : null;
            if (cap != null && cap <= 0) cap = null;

            List<Double> baseJumps = new ArrayList<>();
            Integer prevV = null;
            LocalDateTime prevAt = null;
            for (Row r : rows) {
                Integer v = r.pools() != null && r.pools().length > idx ? r.pools()[idx] : null;
                if (v == null) continue;
                if (c.inWindow(r.at())) {
                    if (v < 0) {
                        c.add(r.at(), "POOL_NEGATIVE", Severity.HIGH, label + " (м³)", (double) v, null,
                                label + " " + fmt(v) + " м³ гэж бичигдсэн — сөрөг байж болохгүй.");
                    } else if (cap != null && v > cap * POOL_OVER_TOLERANCE) {
                        c.add(r.at(), "POOL_OVER", Severity.HIGH, label + " (м³)", (double) v, null,
                                label + " " + fmt(v) + " м³ — багтаамж " + fmt(cap) + " м³-ээс " + Math.round((v / cap - 1) * 100)
                                        + "% их. Өндрийн оронд эзлэхүүн (эсвэл эсрэгээр) бичсэн, эсвэл станцын тохиргооны багтаамж буруу байж болзошгүй.");
                    }
                }
                if (prevV != null) {
                    long h = Math.max(1, Duration.between(prevAt, r.at()).toHours());
                    if (h <= 2) {
                        double perHour = Math.abs(v - prevV) / (double) h;
                        if (c.inBaseline(r.at())) baseJumps.add(perHour);
                        else if (c.inWindow(r.at()) && cap != null && perHour > cap * POOL_JUMP_SHARE) {
                            Robust b = robust(baseJumps);
                            boolean usual = b.n() >= MIN_BASELINE && perHour <= b.median() + Z_MEDIUM * b.scale();
                            if (!usual) {
                                c.add(r.at(), "POOL_JUMP", Severity.MEDIUM, label + " (м³)", (double) v, null,
                                        label + " " + fmt(prevV) + " → " + fmt(v) + " м³ (" + hm(prevAt) + " → " + hm(r.at())
                                                + ") — багтаамжийн " + Math.round(perHour / cap * 100) + "% нэг цагт өөрчлөгдсөн.");
                            }
                        }
                    }
                }
                prevV = v;
                prevAt = r.at();
            }
        }
    }

    // ─── Худаг ───

    private static void checkWells(Ctx c, List<Row> rows) {
        Integer total = c.st.wellTotal();
        if (total == null || total <= 0) return;
        Integer lastSum = null;
        for (Row r : rows) {
            if (!c.inWindow(r.at())) continue;
            if (r.wellWorking() == null && r.wellPending() == null && r.wellRepairing() == null) continue;
            int sum = n(r.wellWorking()) + n(r.wellPending()) + n(r.wellRepairing());
            if (sum > total && !Objects.equals(sum, lastSum)) {
                c.add(r.at(), "WELL_COUNT", Severity.MEDIUM, "Худаг", (double) sum, null,
                        "Ажиллаж буй " + n(r.wellWorking()) + " + бэлтгэлд " + n(r.wellPending()) + " + засварт " + n(r.wellRepairing())
                                + " = " + sum + " худаг — станцын нийт " + total + " худгаас их.");
            }
            lastSum = sum;
        }
    }

    // ─── Станцын мэдрэгч (pressure_values / temperature_values JSON) ───

    static Map<String, Double> parseValues(String json) {
        Map<String, Double> m = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return m;
        try {
            JsonNode arr = JSON.readTree(json);
            if (!arr.isArray()) return m;
            for (JsonNode n : arr) {
                String name = n.path("name").asText("").trim();
                JsonNode v = n.get("value");
                if (name.isEmpty() || v == null || v.isNull()) continue;
                String s = v.asText("").trim().replace(',', '.');
                if (s.isEmpty()) continue;
                try { m.put(name, Double.parseDouble(s)); } catch (NumberFormatException ignore) { }
            }
        } catch (Exception ignore) { }
        return m;
    }

    private static void checkSensors(Ctx c, List<Row> rows, Function<Row, String> get, String kindLabel) {
        Map<String, List<Double>> base = new HashMap<>();
        record Obs(LocalDateTime at, String name, double v) {}
        List<Obs> win = new ArrayList<>();
        for (Row r : rows) {
            boolean b = c.inBaseline(r.at()), w = c.inWindow(r.at());
            if (!b && !w) continue;
            parseValues(get.apply(r)).forEach((name, v) -> {
                if (b) base.computeIfAbsent(name, x -> new ArrayList<>()).add(v);
                else win.add(new Obs(r.at(), name, v));
            });
        }
        for (Obs o : win) {
            String metric = kindLabel + " · " + o.name();
            if (o.v() < 0) {
                c.add(o.at(), "PUMP_IMPOSSIBLE", Severity.HIGH, metric, o.v(), null, metric + " " + fmt(o.v()) + " — сөрөг утга.");
                continue;
            }
            Robust b = robust(base.getOrDefault(o.name(), List.of()));
            Severity sev = outlier(b, o.v());
            if (sev != null) {
                c.add(o.at(), "SENSOR_OUTLIER", sev, metric, o.v(), b,
                        metric + " " + fmt(o.v()) + " — ердийн утга " + fmt(b.median()) + " (хэвийн хүрээ ~"
                                + fmt(Math.max(0, b.median() - Z_MEDIUM * b.scale())) + "–" + fmt(b.median() + Z_MEDIUM * b.scale()) + ").");
            }
        }
    }

    // ─── Насос (hourly_ws_second) ───

    private static void checkPumps(Ctx c, List<Pump> pumps) {
        // суурь: генератор × үзүүлэлт, зөвхөн ажиллаж байсан (status 1) эсвэл станцын нийтлэг мөр (gen 0)
        Map<String, List<Double>> base = new HashMap<>();
        for (Pump p : pumps) {
            if (!c.inBaseline(p.at()) || !counts(p)) continue;
            p.m().forEach((k, v) -> { if (v != null) base.computeIfAbsent(p.gen() + "|" + k, x -> new ArrayList<>()).add(v); });
        }
        for (Pump p : pumps) {
            if (!c.inWindow(p.at())) continue;
            String who = p.gen() == 0 ? "Станц" : "Насос №" + p.gen();
            Double freq = p.m().get("frequency"), cur = p.m().get("current");

            if (p.gen() > 0 && (p.status() == 2 || p.status() == 3) && (pos(cur) || pos(freq))) {
                c.add(p.at(), "PUMP_IDLE_POWERED", Severity.MEDIUM, who, pos(cur) ? cur : freq, null,
                        who + " «" + (p.status() == 2 ? "Бэлтгэлд" : "Засварт") + "» гэж бичигдсэн атлаа "
                                + (pos(cur) ? "гүйдэл " + fmt(cur) + " А" : "давтамж " + fmt(freq) + " Гц") + " байна — төлөв эсвэл утга буруу.");
                continue;
            }
            if (p.gen() > 0 && p.status() == 1 && ((freq != null && freq == 0) || (cur != null && cur == 0))) {
                c.add(p.at(), "PUMP_RUNNING_ZERO", Severity.MEDIUM, who, 0.0, null,
                        who + " «Ажиллаж байгаа» гэж бичигдсэн атлаа " + (cur != null && cur == 0 ? "гүйдэл" : "давтамж") + " 0 байна.");
                continue;
            }
            if (!counts(p)) continue;
            if (freq != null && (freq < 0 || freq > MAX_FREQUENCY_HZ)) {
                c.add(p.at(), "PUMP_IMPOSSIBLE", Severity.HIGH, who + " · " + PUMP_METRICS.get("frequency"), freq, null,
                        who + "-ын давтамж " + fmt(freq) + " Гц — боломжгүй утга (0–" + (int) MAX_FREQUENCY_HZ + ").");
                continue;
            }
            for (Map.Entry<String, String> e : PUMP_METRICS.entrySet()) {
                Double v = p.m().get(e.getKey());
                if (v == null) continue;
                String metric = who + " · " + e.getValue();
                if (v < 0 && !e.getKey().startsWith("temperature")) {
                    c.add(p.at(), "PUMP_IMPOSSIBLE", Severity.HIGH, metric, v, null, metric + " " + fmt(v) + " — сөрөг утга.");
                    continue;
                }
                Robust b = robust(base.getOrDefault(p.gen() + "|" + e.getKey(), List.of()));
                Severity sev = outlier(b, v);
                if (sev == null) continue;
                c.add(p.at(), "PUMP_OUTLIER", sev, metric, v, b,
                        metric + " " + fmt(v) + " — энэ " + (p.gen() == 0 ? "станцын" : "насосны") + " ердийн утга " + fmt(b.median())
                                + " (хэвийн хүрээ ~" + fmt(Math.max(0, b.median() - Z_MEDIUM * b.scale())) + "–"
                                + fmt(b.median() + Z_MEDIUM * b.scale()) + ").");
            }
        }
    }

    /** Статистикт тооцох мөр: ажиллаж буй насос эсвэл станцын нийтлэг мөр. */
    private static boolean counts(Pump p) {
        return (p.gen() > 0 && p.status() == 1) || (p.gen() == 0 && p.status() == 0);
    }

    // ─── Бүртгэлийн бүрдэл ───

    private static void checkCoverage(Ctx c, List<Row> rows, LocalDate from, LocalDate to) {
        // Цаг бүр бүртгэдэг станц эсэх: суурийн ээлжүүдийн ≥50%-д мөртэй, мөртэй ээлжинд дунджаар ≥12 цаг
        Map<LocalDate, Set<Integer>> byShift = new HashMap<>();
        for (Row r : rows) byShift.computeIfAbsent(shiftDate(r.at()), d -> new HashSet<>()).add(r.at().getHour());
        LocalDate baseFrom = from.minusDays(BASELINE_DAYS);
        int activeDays = 0, hours = 0;
        for (LocalDate d = baseFrom; d.isBefore(from); d = d.plusDays(1)) {
            Set<Integer> hs = byShift.get(d);
            if (hs != null && !hs.isEmpty()) { activeDays++; hours += hs.size(); }
        }
        if (activeDays < BASELINE_DAYS / 2 || hours / (double) activeDays < 12) return;

        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            Set<Integer> hs = byShift.getOrDefault(d, Set.of());
            List<LocalDateTime> due = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                LocalDateTime slot = shiftStart(d).plusHours(i);
                if (!slot.plusHours(1).plusMinutes(REPORT_DEADLINE_MIN).isAfter(c.now)) due.add(slot);
            }
            if (due.isEmpty()) continue;
            if (hs.isEmpty()) {
                if (due.size() >= 6) {
                    c.add(due.get(due.size() - 1), "STATION_SILENT", Severity.HIGH, "Бүртгэл", 0.0, null,
                            d + "-ний ээлжид (" + hm(due.get(0)) + "-аас хойш) нэг ч цагийн бүртгэл ороогүй. Ердийн үед өдөрт ~"
                                    + Math.round(hours / (double) activeDays) + " цаг бүртгэдэг станц.");
                }
                continue;
            }
            int i = 0;
            while (i < due.size()) {
                if (hs.contains(due.get(i).getHour())) { i++; continue; }
                int j = i;
                while (j + 1 < due.size() && !hs.contains(due.get(j + 1).getHour())) j++;
                int len = j - i + 1;
                if (len >= MISSING_RUN_MIN) {
                    c.add(due.get(j), "MISSING_HOURS", len >= 6 ? Severity.MEDIUM : Severity.LOW, "Бүртгэл", (double) len, null,
                            hm(due.get(i)) + "–" + hm(due.get(j).plusHours(1)) + " хооронд " + len + " цагийн бүртгэл дараалан ороогүй.");
                }
                i = j + 1;
            }
        }
    }

    // ─────────────────────────── туслах ───────────────────────────

    private static int n(Integer v) { return v == null ? 0 : v; }

    private static boolean pos(Double v) { return v != null && v > 0; }

    static Double round(double v) {
        if (!Double.isFinite(v)) return null;
        return Math.abs(v) >= 100 ? (double) Math.round(v) : Math.round(v * 100) / 100.0;
    }

    static String fmt(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-9) return String.format(Locale.ROOT, "%,d", (long) Math.rint(v)).replace(',', ' ');
        return Math.abs(v) >= 100 ? String.format(Locale.ROOT, "%,.0f", v).replace(',', ' ') : String.format(Locale.ROOT, "%.2f", v);
    }

    private static String hm(LocalDateTime t) {
        return String.format("%02d/%02d %02d:00", t.getMonthValue(), t.getDayOfMonth(), t.getHour());
    }
}
