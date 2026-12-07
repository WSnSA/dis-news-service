package mn.usug.dis_news_service.Controller;

import lombok.RequiredArgsConstructor;
import mn.usug.dis_news_service.Service.HourlyAnomalyService;
import mn.usug.dis_news_service.Service.UserContext;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.Map;

/**
 * «Сэжигтэй үзүүлэлт» — ус хангамжийн цагийн бүртгэлийн гажиг (зөвхөн уншина).
 * ERP-ийн «Сэжигтэй үзүүлэлт» хуудас {@code /disnews-api/anomaly/hourly}-аар дуудна.
 */
@RestController
@RequestMapping("/anomaly")
@RequiredArgsConstructor
public class AnomalyController {

    private final HourlyAnomalyService service;

    /** жишээ: /api/anomaly/hourly?date=2026-12-02&days=3 — date: шалгах сүүлийн ээлж (07:00-аас эхэлдэг өдөр). */
    @GetMapping("/hourly")
    public Map<String, Object> hourly(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false, defaultValue = "1") int days,
            @RequestParam(required = false, defaultValue = "false") boolean refresh) {
        // Энэ сервис бүх замыг permitAll-оор нээдэг тул энд нэвтэрсэн хэрэглэгч шаардана (ERP proxy токен дамжуулна)
        if (UserContext.getUserId() == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return service.check(date, days, refresh);
    }
}
