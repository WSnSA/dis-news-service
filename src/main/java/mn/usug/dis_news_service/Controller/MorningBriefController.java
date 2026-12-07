package mn.usug.dis_news_service.Controller;

import lombok.RequiredArgsConstructor;
import mn.usug.dis_news_service.Service.MorningBriefService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * «Диспетчерийн өглөөний товч».
 *  GET  /morning-brief/latest          — хамгийн сүүлийн товч (Хянах самбарын карт); байхгүй бол 204
 *  GET  /morning-brief?date=yyyy-MM-dd — тухайн ээлжийн товч; байхгүй бол 204
 *  GET  /morning-brief/list?limit=30   — түүх
 *  POST /morning-brief/generate?date=  — гараар (дахин) үүсгэх; date хоосон бол сүүлийн дууссан ээлж
 */
@RestController
@RequestMapping("/morning-brief")
@RequiredArgsConstructor
public class MorningBriefController {

    private final MorningBriefService service;

    @GetMapping("/latest")
    public ResponseEntity<Map<String, Object>> latest() {
        return service.latest().map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> byDate(
            @RequestParam("date") @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate date) {
        return service.byDate(date).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @GetMapping("/list")
    public List<Map<String, Object>> list(@RequestParam(value = "limit", defaultValue = "30") int limit) {
        return service.list(limit);
    }

    @PostMapping("/generate")
    public Map<String, Object> generate(
            @RequestParam(value = "date", required = false) @DateTimeFormat(pattern = "yyyy-MM-dd") LocalDate date) {
        return service.regenerate(date);
    }
}
