package mn.usug.dis_news_service.Entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * «Диспетчерийн өглөөний товч» — өнгөрсөн ээлжийн DIS өгөгдлөөс автоматаар бичсэн 5–6 мөр дүгнэлт.
 * Ээлж бүрт нэг мөр (brief_date unique). Шөнийн batch эсвэл гараар дахин үүсгэхэд дарж бичнэ.
 * Migration: db_migration_morning_brief.sql
 */
@Entity
@Table(name = "dispatcher_morning_brief")
@Data
public class MorningBrief {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Дүгнэсэн ээлжийн өдөр (07:00 – маргаашийн 06:59) */
    @Column(name = "brief_date", nullable = false, unique = true)
    private LocalDate briefDate;

    @Column(name = "title", length = 255)
    private String title;

    /** Мөрүүд — '\n'-ээр тусгаарласан */
    @Column(name = "body", columnDefinition = "TEXT")
    private String body;

    /** OK | WARN | ALERT — самбарын картын өнгө */
    @Column(name = "level", length = 10)
    private String level;

    /** Тооцоонд орсон тоонууд (JSON) — дараа нь шалгах, харьцуулахад */
    @Column(name = "stats_json", columnDefinition = "TEXT")
    private String statsJson;

    /** BATCH | MANUAL */
    @Column(name = "source", length = 10)
    private String source;

    @Column(name = "generated_at")
    private LocalDateTime generatedAt;

    @Column(name = "generated_by")
    private Integer generatedBy;
}
