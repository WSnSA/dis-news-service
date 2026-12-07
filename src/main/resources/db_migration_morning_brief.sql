-- ============================================================================
--  «Диспетчерийн өглөөний товч» — шөнийн batch-ийн хүснэгт + цэс
--
--  1) dispatcher_morning_brief хүснэгт (ээлж бүрт нэг мөр)
--  2) "Өглөөний товч" цэс («Сарын мэдээ»-тэй нэг эцэг цэсэнд)
--  Цэс үүссэний дараа "Эрх" UI-аас диспетчер, удирдлагад canView өгнө.
--  (Хянах самбарын карт нь эрхээс үл хамааран харагдана.)
--
--  ЭХЛЭЭД локал DB (127.0.0.1:3307) дээр туршина уу.
-- ============================================================================

CREATE TABLE IF NOT EXISTS dispatcher_morning_brief (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    brief_date    DATE         NOT NULL,
    title         VARCHAR(255) NULL,
    body          TEXT         NULL,
    level         VARCHAR(10)  NULL,
    stats_json    TEXT         NULL,
    source        VARCHAR(10)  NULL,
    generated_at  DATETIME     NULL,
    generated_by  INT          NULL,
    UNIQUE KEY uk_morning_brief_date (brief_date)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

INSERT INTO menu (parent_id, name, icon, path, component, active_flag, sort_order, created_date)
SELECT (SELECT r.parent_id FROM (SELECT * FROM menu) r WHERE r.component = 'pages/monthly-water-report/monthly-water-report.component' LIMIT 1),
       'Өглөөний товч', 'pi pi-sun', 'pages/morning-brief',
       'pages/morning-brief/morning-brief.component', 1,
       (SELECT COALESCE(MAX(m.sort_order), 0) + 1 FROM (SELECT * FROM menu) m), NOW()
WHERE NOT EXISTS (
    SELECT 1 FROM (SELECT * FROM menu) mm
    WHERE mm.component = 'pages/morning-brief/morning-brief.component'
);

-- ── Буцаах (rollback) ──
-- UPDATE menu SET active_flag = 0 WHERE component = 'pages/morning-brief/morning-brief.component';
-- DROP TABLE dispatcher_morning_brief;
