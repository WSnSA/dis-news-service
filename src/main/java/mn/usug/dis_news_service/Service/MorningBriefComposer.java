package mn.usug.dis_news_service.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * «Диспетчерийн өглөөний товч»-ийн текстийг тоонуудаас бичнэ. DB-гүй — тест: MorningBriefComposerTest.
 * AI ашиглахгүй, тогтсон загвараар 5 мөр (сэжигтэй үзүүлэлттэй бол 6) гаргана (мэдээлэлгүй хэсгийг товчоор тэмдэглэнэ).
 */
public final class MorningBriefComposer {

    private MorningBriefComposer() {}

    /** 7 хоногийн дунджаас ийм хувиас их зөрвөл анхааруулга (WARN) */
    static final double WARN_PCT = 10.0;
    /** Эх үүсвэрийн ус ийм хувиас их буурвал ALERT */
    static final double ALERT_DROP_PCT = 15.0;

    /**
     * @param sourceWater  эх үүсвэр + ЖС станцуудын FM өсөлт (м³), null = бүртгэлгүй
     * @param sourceAvg7   өмнөх 7 ээлжийн дундаж (өгөгдөлтэй ээлжүүдээр), null = суурьгүй
     * @param transWater   дамжуулан шахах станцуудын FM өсөлт (м³)
     * @param treated      цэвэрлэсэн ус (м³), null = бүртгэлгүй
     * @param anomalyTop   хамгийн олон (ноцтой+дунд) сэжигтэй үзүүлэлттэй станц, null = байхгүй
     * @param missing      ээлжид нэг ч цагийн бүртгэл ороогүй станцууд
     */
    public record Stats(
            LocalDate date,
            Long sourceWater, Long sourceAvg7, Long transWater,
            int wellWorking, int wellPending, int wellRepair,
            int pumpWorking, int pumpPending, int pumpRepair,
            Double treated, Double treatedAvg7, int stPumpRepair,
            int anomalyHigh, int anomalyMedium, String anomalyTop, int anomalyTopCount,
            int stationTotal, List<String> missing,
            int vehiclesOut, int vehiclesInRepair
    ) {}

    public record Result(String title, List<String> lines, String level) {}

    /**
     * @param includeAnomaly «Сэжигтэй үзүүлэлт» мөрийг оруулах эсэх (morning-brief.include-anomaly, анхдагч false).
     *                       false үед гажиг товчийн түвшинд (level) ч нөлөөлөхгүй.
     */
    public static Result compose(Stats s, boolean includeAnomaly) {
        List<String> lines = new ArrayList<>();
        int level = 0; // 0 OK, 1 WARN, 2 ALERT

        // 1. Ус хангамж
        Double srcPct = pct(s.sourceWater() == null ? null : s.sourceWater().doubleValue(),
                s.sourceAvg7() == null ? null : s.sourceAvg7().doubleValue());
        if (s.sourceWater() == null || s.sourceWater() <= 0) {
            lines.add("Ус хангамж: эх үүсвэрийн FM заалт бүртгэгдээгүй байна.");
            level = Math.max(level, 1);
        } else {
            StringBuilder b = new StringBuilder("Ус хангамж: эх үүсвэрээс ")
                    .append(m3(s.sourceWater())).append(" ус олборлосон");
            b.append(srcPct == null ? "" : " — " + vsAvg(srcPct));
            if (s.transWater() != null && s.transWater() > 0)
                b.append("; дамжуулан шахах станцуудаар ").append(m3(s.transWater()));
            lines.add(b.append('.').toString());
            if (srcPct != null && srcPct <= -ALERT_DROP_PCT) level = 2;
            else if (srcPct != null && Math.abs(srcPct) >= WARN_PCT) level = Math.max(level, 1);
        }

        // 2. Тоног төхөөрөмж
        int wellTotal = s.wellWorking() + s.wellPending() + s.wellRepair();
        int pumpTotal = s.pumpWorking() + s.pumpPending() + s.pumpRepair();
        List<String> eq = new ArrayList<>();
        if (wellTotal > 0)
            eq.add("худаг " + s.wellWorking() + "/" + wellTotal + " ажиллаж, " + s.wellRepair() + " засварт (бэлэн " + ready(s.wellRepair(), wellTotal) + "%)");
        if (pumpTotal > 0)
            eq.add("насос " + s.pumpWorking() + "/" + pumpTotal + " ажиллаж, " + s.pumpRepair() + " засварт (бэлэн " + ready(s.pumpRepair(), pumpTotal) + "%)");
        lines.add(eq.isEmpty() ? "Тоног төхөөрөмж: мэдээлэл ороогүй." : "Тоног төхөөрөмж: " + String.join("; ", eq) + ".");
        if ((wellTotal > 0 && ready(s.wellRepair(), wellTotal) < 50) || (pumpTotal > 0 && ready(s.pumpRepair(), pumpTotal) < 50))
            level = 2;

        // 3. Цэвэрлэх байгууламж
        if (s.treated() == null || s.treated() <= 0) {
            lines.add("Цэвэрлэх байгууламж: цэвэрлэсэн усны бүртгэл ороогүй.");
            level = Math.max(level, 1);
        } else {
            Double stPct = pct(s.treated(), s.treatedAvg7());
            StringBuilder b = new StringBuilder("Цэвэрлэх байгууламж: ")
                    .append(m3(Math.round(s.treated()))).append(" бохир ус цэвэрлэсэн");
            if (stPct != null) b.append(" — ").append(vsAvg(stPct));
            if (s.stPumpRepair() > 0) b.append("; засварт насос ").append(s.stPumpRepair());
            lines.add(b.append('.').toString());
            if (stPct != null && Math.abs(stPct) >= WARN_PCT) level = Math.max(level, 1);
        }

        // 4. Сэжигтэй үзүүлэлт (түр хасагдсан — тохиргоогоор асаана)
        if (!includeAnomaly) {
            // мөр гаргахгүй
        } else if (s.anomalyHigh() + s.anomalyMedium() == 0) {
            lines.add("Сэжигтэй үзүүлэлт: ноцтой, дунд зэргийн гажиг илрээгүй.");
        } else {
            StringBuilder b = new StringBuilder("Сэжигтэй үзүүлэлт: ");
            List<String> p = new ArrayList<>();
            if (s.anomalyHigh() > 0) p.add(s.anomalyHigh() + " ноцтой");
            if (s.anomalyMedium() > 0) p.add(s.anomalyMedium() + " дунд зэргийн");
            b.append(String.join(", ", p));
            if (s.anomalyTop() != null) b.append(" — хамгийн олон нь ").append(s.anomalyTop()).append(" (").append(s.anomalyTopCount()).append(')');
            lines.add(b.append('.').toString());
            level = Math.max(level, s.anomalyHigh() > 0 ? 2 : 1);
        }

        // 5. Бүртгэлийн бүрэн байдал
        List<String> missing = s.missing() == null ? List.of() : s.missing();
        if (s.stationTotal() > 0) {
            if (missing.isEmpty()) {
                lines.add("Бүртгэл: " + s.stationTotal() + " станц бүгд мэдээ оруулсан.");
            } else {
                int shown = Math.min(4, missing.size());
                String names = String.join(", ", missing.subList(0, shown)) + (missing.size() > shown ? " г.м." : "");
                lines.add("Бүртгэл: " + s.stationTotal() + " станцаас " + (s.stationTotal() - missing.size())
                        + " нь мэдээ оруулсан; ороогүй — " + names + (names.endsWith(".") ? "" : "."));
                level = Math.max(level, 1);
            }
        }

        // 6. Автомашин
        lines.add("Автомашин: " + s.vehiclesOut() + " машин ажилд гарсан, " + s.vehiclesInRepair() + " машин засварт байна.");

        String title = s.date().getMonthValue() + " сарын " + String.format("%02d", s.date().getDayOfMonth())
                + "-ны ээлжийн товч (07:00–07:00)";
        return new Result(title, lines, level == 2 ? "ALERT" : level == 1 ? "WARN" : "OK");
    }

    /* ── туслах ── */

    /** (утга − дундаж) / дундаж × 100; дундаж байхгүй бол null */
    static Double pct(Double value, Double avg) {
        if (value == null || avg == null || avg <= 0) return null;
        return (value - avg) / avg * 100.0;
    }

    static String vsAvg(double pct) {
        if (Math.abs(pct) < 1.0) return "7 хоногийн дундажтай ойролцоо";
        return "7 хоногийн дунджаас " + String.format(Locale.US, "%.1f", Math.abs(pct)) + "%-иар " + (pct > 0 ? "их" : "бага");
    }

    /** ≥10 000 м³ бол «245.3 мян.м³», бусад үед «8 450 м³» */
    static String m3(long v) {
        if (Math.abs(v) >= 10_000) return String.format(Locale.US, "%.1f мян.м³", v / 1000.0);
        return String.format(Locale.US, "%,d м³", v).replace(',', ' ');
    }

    /** Бэлэн байдал = (нийт − засварт) / нийт × 100 (самбарын томъёотой ижил) */
    static int ready(int repair, int total) {
        if (total <= 0) return 0;
        return (int) Math.round((total - repair) * 100.0 / total);
    }
}
