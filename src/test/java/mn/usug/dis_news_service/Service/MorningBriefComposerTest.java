package mn.usug.dis_news_service.Service;

import mn.usug.dis_news_service.Service.MorningBriefComposer.Result;
import mn.usug.dis_news_service.Service.MorningBriefComposer.Stats;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MorningBriefComposerTest {

    static final LocalDate DAY = LocalDate.of(2026, 12, 6);

    static Stats normal() {
        return new Stats(DAY, 245_300L, 243_000L, 180_100L,
                120, 22, 8, 45, 22, 3,
                160_200.0, 158_000.0, 0,
                0, 0, null, 0,
                30, List.of(),
                42, 5);
    }

    @Test
    void normalDayIsOkAndFiveLines() {
        Result r = MorningBriefComposer.compose(normal(), false);
        assertEquals("OK", r.level());
        assertEquals(5, r.lines().size());   // «Сэжигтэй үзүүлэлт» анхдагчаар хасагдсан
        assertEquals("12 сарын 06-ны ээлжийн товч (07:00–07:00)", r.title());
        assertTrue(r.lines().get(0).contains("245.3 мян.м³"), r.lines().get(0));
        assertTrue(r.lines().get(0).contains("дамжуулан шахах станцуудаар 180.1 мян.м³"));
        assertTrue(r.lines().get(1).contains("худаг 120/150 ажиллаж, 8 засварт (бэлэн 95%)"), r.lines().get(1));
        assertTrue(r.lines().get(1).contains("насос 45/70 ажиллаж, 3 засварт (бэлэн 96%)"), r.lines().get(1));
        assertTrue(r.lines().stream().noneMatch(l -> l.startsWith("Сэжигтэй")));
        assertEquals("Бүртгэл: 30 станц бүгд мэдээ оруулсан.", r.lines().get(3));
        assertEquals("Автомашин: 42 машин ажилд гарсан, 5 машин засварт байна.", r.lines().get(4));
    }

    @Test
    void sourceDropAboveFifteenPercentIsAlert() {
        Stats s = normal();
        s = new Stats(s.date(), 200_000L, 243_000L, s.transWater(), s.wellWorking(), s.wellPending(), s.wellRepair(),
                s.pumpWorking(), s.pumpPending(), s.pumpRepair(), s.treated(), s.treatedAvg7(), s.stPumpRepair(),
                0, 0, null, 0, s.stationTotal(), s.missing(), s.vehiclesOut(), s.vehiclesInRepair());
        Result r = MorningBriefComposer.compose(s, false);
        assertEquals("ALERT", r.level());
        assertTrue(r.lines().get(0).contains("17.7%-иар бага"), r.lines().get(0));
    }

    @Test
    void anomaliesWhenEnabledAndMissingStations() {
        Stats s = normal();
        s = new Stats(s.date(), s.sourceWater(), s.sourceAvg7(), s.transWater(), s.wellWorking(), s.wellPending(), s.wellRepair(),
                s.pumpWorking(), s.pumpPending(), s.pumpRepair(), s.treated(), s.treatedAvg7(), 2,
                0, 4, "Гачуурт", 3, 30, List.of("Яармаг", "Нисэх", "Орбит", "Дамба", "Толгойт"), s.vehiclesOut(), s.vehiclesInRepair());
        Result r = MorningBriefComposer.compose(s, true);
        assertEquals("WARN", r.level());
        assertEquals("Сэжигтэй үзүүлэлт: 4 дунд зэргийн — хамгийн олон нь Гачуурт (3).", r.lines().get(3));
        assertEquals("Бүртгэл: 30 станцаас 25 нь мэдээ оруулсан; ороогүй — Яармаг, Нисэх, Орбит, Дамба г.м.", r.lines().get(4));
        assertTrue(r.lines().get(2).endsWith("засварт насос 2."), r.lines().get(2));
    }

    @Test
    void anomalyExcludedDoesNotAffectTextOrLevel() {
        Stats s = normal();
        s = new Stats(s.date(), s.sourceWater(), s.sourceAvg7(), s.transWater(), s.wellWorking(), s.wellPending(), s.wellRepair(),
                s.pumpWorking(), s.pumpPending(), s.pumpRepair(), s.treated(), s.treatedAvg7(), 0,
                5, 4, "Гачуурт", 6, 30, List.of(), s.vehiclesOut(), s.vehiclesInRepair());
        Result r = MorningBriefComposer.compose(s, false);
        assertEquals("OK", r.level());
        assertEquals(5, r.lines().size());
        assertTrue(r.lines().stream().noneMatch(l -> l.contains("Сэжигтэй") || l.contains("Гачуурт")));
    }

    @Test
    void noDataStillProducesBrief() {
        Stats s = new Stats(DAY, null, null, null, 0, 0, 0, 0, 0, 0, null, null, 0,
                1, 0, "Төв", 1, 0, List.of(), 0, 0);
        Result r = MorningBriefComposer.compose(s, false);
        assertEquals("WARN", r.level());    // FM, цэвэрлэсэн усны бүртгэлгүй
        assertEquals("Ус хангамж: эх үүсвэрийн FM заалт бүртгэгдээгүй байна.", r.lines().get(0));
        assertEquals("Тоног төхөөрөмж: мэдээлэл ороогүй.", r.lines().get(1));
        assertEquals(4, r.lines().size()); // станцгүй үед бүртгэлийн мөр гарахгүй
    }

    @Test
    void formatting() {
        assertEquals("8 450 м³", MorningBriefComposer.m3(8450));
        assertEquals("12.0 мян.м³", MorningBriefComposer.m3(12_000));
        assertEquals("7 хоногийн дундажтай ойролцоо", MorningBriefComposer.vsAvg(0.4));
        assertNull(MorningBriefComposer.pct(100.0, null));
    }

    @Test
    void lastCompletedShift() {
        // 07:10 → өчигдрийн ээлж; 02:00 → уржигдрын (өчигдрийн ээлж дуусаагүй)
        assertEquals(DAY, MorningBriefService.lastCompletedShift(LocalDateTime.of(2026, 12, 7, 7, 10)));
        assertEquals(DAY.minusDays(1), MorningBriefService.lastCompletedShift(LocalDateTime.of(2026, 12, 7, 2, 0)));
    }
}
