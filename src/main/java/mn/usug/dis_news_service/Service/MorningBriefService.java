package mn.usug.dis_news_service.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import mn.usug.dis_news_service.DAO.MenuDAO;
import mn.usug.dis_news_service.DAO.MorningBriefRepository;
import mn.usug.dis_news_service.DAO.VehicleRepairRepository;
import mn.usug.dis_news_service.DAO.VehiclesToOutRepository;
import mn.usug.dis_news_service.DTO.SewageTreatmentSummaryDto;
import mn.usug.dis_news_service.Entity.Menu;
import mn.usug.dis_news_service.Entity.MorningBrief;
import mn.usug.dis_news_service.Model.HourlyReport;
import mn.usug.dis_news_service.Service.HourlyAnomalyRules.Finding;
import mn.usug.dis_news_service.Service.HourlyAnomalyRules.Severity;
import mn.usug.dis_news_service.Service.MorningBriefComposer.Result;
import mn.usug.dis_news_service.Service.MorningBriefComposer.Stats;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * «Диспетчерийн өглөөний товч» — өнгөрсөн (дууссан) ээлжийн DIS өгөгдлийг нэгтгэж 6 мөр дүгнэлт бичнэ,
 * Хянах самбар болон «Өглөөний товч» цэсэнд харагдана.
 *
 * Эх өгөгдөл (зөвхөн уншина, бусад сервисийг өөрчлөхгүй):
 *  - Ус хангамж / тоног: MainService.getDailyReportBatch (Хянах самбартай ижил тооцоо)
 *  - Цэвэрлэх байгууламж: SewageTreatmentService.getDailySummary
 *  - Сэжигтэй үзүүлэлт: HourlyAnomalyService.check(date, 1) — зөвхөн morning-brief.include-anomaly=true үед
 *  - Автомашин: vehicles_to_out (тухайн өдөр), нээлттэй засвар
 *
 * Batch: morning-brief.cron (анхдагч 07:10 UB). Ээлж 06:59-д дуусдаг тул түүнээс өмнө ажиллавал
 * сүүлийн БҮРЭН ээлжийг (өмнөх өдрийнхийг) дүгнэнэ — дутуу ээлжийг хэзээ ч дүгнэхгүй.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MorningBriefService {

    private static final String UB_NAME = "Asia/Ulaanbaatar";
    private static final ZoneId UB = ZoneId.of(UB_NAME);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final int AVG_DAYS = 7;

    private final MorningBriefRepository repo;
    private final MenuDAO menuDAO;
    private final MainService mainService;
    private final SewageTreatmentService sewageService;
    private final HourlyAnomalyService anomalyService;
    private final VehiclesToOutRepository vehiclesToOutRepo;
    private final VehicleRepairRepository vehicleRepairRepo;

    /** «Сэжигтэй үзүүлэлт»-ийг товчид оруулах эсэх — одоохондоо хасагдсан */
    @Value("${morning-brief.include-anomaly:false}")
    private boolean includeAnomaly;

    /** Сүүлийн дууссан ээлж: одоогийн ээлжийн өмнөх өдөр */
    public static LocalDate lastCompletedShift(LocalDateTime now) {
        return HourlyAnomalyRules.shiftDate(now).minusDays(1);
    }

    /* ══════════════ Batch ══════════════ */

    @Scheduled(cron = "${morning-brief.cron:0 10 7 * * *}", zone = UB_NAME)
    public void nightly() {
        LocalDate target = lastCompletedShift(LocalDateTime.now(UB));
        try {
            generate(target, "BATCH", null);
            log.info("Өглөөний товч үүсгэлээ: {}", target);
        } catch (Exception e) {
            log.error("Өглөөний товч үүсгэж чадсангүй: {}", target, e);
        }
    }

    /* ══════════════ Унших ══════════════ */

    public Optional<Map<String, Object>> latest() {
        return repo.findFirstByOrderByBriefDateDesc().map(MorningBriefService::toDto);
    }

    public Optional<Map<String, Object>> byDate(LocalDate date) {
        return repo.findByBriefDate(date).map(MorningBriefService::toDto);
    }

    public List<Map<String, Object>> list(int limit) {
        int n = Math.max(1, Math.min(120, limit));
        return repo.findAllByOrderByBriefDateDesc(PageRequest.of(0, n)).stream().map(MorningBriefService::toDto).toList();
    }

    /* ══════════════ Үүсгэх ══════════════ */

    /** Гараар (дахин) үүсгэх — зөвхөн дууссан ээлжид */
    public Map<String, Object> regenerate(LocalDate date) {
        LocalDate last = lastCompletedShift(LocalDateTime.now(UB));
        if (date == null) date = last;
        if (date.isAfter(last))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ээлж дуусаагүй байна — зөвхөн " + last + " хүртэлх ээлжийг дүгнэнэ.");
        return toDto(generate(date, "MANUAL", UserContext.getUserId()));
    }

    synchronized MorningBrief generate(LocalDate date, String source, Integer userId) {
        Stats stats = collect(date);
        Result r = MorningBriefComposer.compose(stats, includeAnomaly);

        MorningBrief b = repo.findByBriefDate(date).orElseGet(MorningBrief::new);
        b.setBriefDate(date);
        b.setTitle(r.title());
        b.setBody(String.join("\n", r.lines()));
        b.setLevel(r.level());
        b.setSource(source);
        b.setGeneratedAt(LocalDateTime.now(UB).withNano(0));
        b.setGeneratedBy(userId);
        try {
            b.setStatsJson(JSON.writeValueAsString(stats));
        } catch (Exception e) {
            b.setStatsJson(null);
        }
        return repo.save(b);
    }

    /* ══════════════ Тоо цуглуулах ══════════════ */

    Stats collect(LocalDate date) {
        List<Menu> source = new ArrayList<>(menuDAO.findByType("source"));
        source.addAll(menuDAO.findByType("js"));
        List<Menu> trans = menuDAO.findByType("transmission");
        List<Menu> pool = menuDAO.findByType("pool");

        List<Integer> srcIds = source.stream().map(Menu::getId).toList();
        List<Integer> transIds = trans.stream().map(Menu::getId).toList();
        List<Integer> poolIds = pool.stream().map(Menu::getId).toList();

        Map<Integer, HourlyReport> src = batch(srcIds, date);
        Map<Integer, HourlyReport> tr = batch(transIds, date);
        Map<Integer, HourlyReport> pl = batch(poolIds, date);

        Long sourceWater = fmSum(src.values());
        Long transWater = fmSum(tr.values());

        // 7 хоногийн дундаж (өгөгдөлтэй ээлжүүдээр)
        List<Long> srcHist = new ArrayList<>();
        List<Double> stHist = new ArrayList<>();
        for (int i = 1; i <= AVG_DAYS; i++) {
            LocalDate d = date.minusDays(i);
            Long w = fmSum(batch(srcIds, d).values());
            if (w != null && w > 0) srcHist.add(w);
            Double t = treated(safeSewage(d));
            if (t != null && t > 0) stHist.add(t);
        }
        Long srcAvg = srcHist.isEmpty() ? null : Math.round(srcHist.stream().mapToLong(Long::longValue).average().orElse(0));
        Double stAvg = stHist.isEmpty() ? null : stHist.stream().mapToDouble(Double::doubleValue).average().orElse(0);

        // Худаг (1-р өргөгч) — эх үүсвэр, ЖС
        int wW = 0, wP = 0, wR = 0;
        for (HourlyReport r : src.values()) {
            wW += n(r.getFirstWorkingCount());
            wP += n(r.getFirstPendingCount());
            wR += n(r.getFirstRepairingCount());
        }
        // Насос (2-р өргөгч) — бүх төрөл
        int pW = 0, pP = 0, pR = 0;
        List<HourlyReport> all = new ArrayList<>();
        all.addAll(src.values());
        all.addAll(tr.values());
        all.addAll(pl.values());
        for (HourlyReport r : all) {
            pW += n(r.getSecondWorkingCount());
            pP += n(r.getSecondPendingCount());
            pR += n(r.getSecondRepairingCount());
        }

        // Бүртгэл ороогүй станц
        Map<Integer, String> names = new HashMap<>();
        for (Menu m : source) names.put(m.getId(), m.getName());
        for (Menu m : trans) names.put(m.getId(), m.getName());
        for (Menu m : pool) names.put(m.getId(), m.getName());
        List<String> missing = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        List<Integer> order = new ArrayList<>(srcIds);
        order.addAll(transIds);
        order.addAll(poolIds);
        Map<Integer, HourlyReport> merged = new HashMap<>();
        merged.putAll(src);
        merged.putAll(tr);
        merged.putAll(pl);
        for (Integer id : order) {
            if (!seen.add(id)) continue;
            HourlyReport r = merged.get(id);
            if (r == null || !r.isHasData()) missing.add(names.getOrDefault(id, "#" + id));
        }

        // Цэвэрлэх байгууламж
        List<SewageTreatmentSummaryDto> st = safeSewage(date);
        Double treated = treated(st);
        int stRepair = st.stream().mapToInt(x -> countNums(x.repairingCount())).sum();

        // Сэжигтэй үзүүлэлт
        int high = 0, med = 0;
        String top = null;
        int topCount = 0;
        if (includeAnomaly) try {
            Object f = anomalyService.check(date, 1, true).get("findings");
            Map<String, Integer> byStation = new LinkedHashMap<>();
            if (f instanceof List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Finding fd) || !date.equals(fd.shiftDate())) continue;
                    if (fd.severity() == Severity.HIGH) high++;
                    else if (fd.severity() == Severity.MEDIUM) med++;
                    else continue;
                    byStation.merge(fd.station(), 1, Integer::sum);
                }
            }
            for (var e : byStation.entrySet())
                if (e.getValue() > topCount) { top = e.getKey(); topCount = e.getValue(); }
        } catch (Exception e) {
            log.warn("Өглөөний товч: сэжигтэй үзүүлэлт уншиж чадсангүй ({})", e.getMessage());
        }

        // Автомашин
        int out = 0, repair = 0;
        try {
            out = vehiclesToOutRepo.findByDate(date).size();
            repair = vehicleRepairRepo.findByActiveFlagAndStatusOrderByStartDateDescIdDesc(1, 0).size();
        } catch (Exception e) {
            log.warn("Өглөөний товч: автомашины мэдээ уншиж чадсангүй ({})", e.getMessage());
        }

        return new Stats(date, sourceWater, srcAvg, transWater,
                wW, wP, wR, pW, pP, pR,
                treated, stAvg, stRepair,
                high, med, top, topCount,
                seen.size(), missing,
                out, repair);
    }

    /* ── туслах ── */

    private Map<Integer, HourlyReport> batch(List<Integer> ids, LocalDate d) {
        return ids.isEmpty() ? Map.of() : mainService.getDailyReportBatch(ids, d);
    }

    /** FM-1 + FM-7 + FM-8 өсөлтийн нийлбэр; ямар ч станц бүртгэлгүй бол null */
    static Long fmSum(Collection<HourlyReport> reports) {
        long s = 0;
        boolean any = false;
        for (HourlyReport r : reports) {
            if (!r.isHasData()) continue;
            any = true;
            s += n(r.getPipeFm1()) + n(r.getPipeFm7()) + n(r.getPipeFm8());
        }
        return any ? s : null;
    }

    private List<SewageTreatmentSummaryDto> safeSewage(LocalDate d) {
        try {
            List<SewageTreatmentSummaryDto> l = sewageService.getDailySummary(d);
            return l == null ? List.of() : l;
        } catch (Exception e) {
            log.warn("Өглөөний товч: цэвэрлэх байгууламж ({}) уншиж чадсангүй ({})", d, e.getMessage());
            return List.of();
        }
    }

    private static Double treated(List<SewageTreatmentSummaryDto> st) {
        if (st.isEmpty()) return null;
        return st.stream().mapToDouble(x -> x.treatedWater() == null ? 0 : x.treatedWater()).sum();
    }

    /** "1,3,5" → 3 (самбарын countNums-тэй ижил) */
    static int countNums(String v) {
        if (v == null || v.isBlank() || "0".equals(v.trim())) return 0;
        return (int) Arrays.stream(v.split(",")).filter(x -> !x.isBlank()).count();
    }

    private static int n(Integer v) {
        return v == null ? 0 : v;
    }

    static Map<String, Object> toDto(MorningBrief b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", b.getId());
        m.put("briefDate", b.getBriefDate() == null ? null : b.getBriefDate().toString());
        m.put("title", b.getTitle());
        m.put("lines", b.getBody() == null || b.getBody().isBlank() ? List.of() : List.of(b.getBody().split("\n")));
        m.put("level", b.getLevel());
        m.put("source", b.getSource());
        m.put("generatedAt", b.getGeneratedAt() == null ? null : b.getGeneratedAt().toString());
        m.put("generatedBy", b.getGeneratedBy());
        Object stats = null;
        if (b.getStatsJson() != null) {
            try {
                stats = JSON.readValue(b.getStatsJson(), new TypeReference<Map<String, Object>>() {});
            } catch (Exception ignore) { }
        }
        m.put("stats", stats);
        return m;
    }
}
