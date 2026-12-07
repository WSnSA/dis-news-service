package mn.usug.dis_news_service.DAO;

import mn.usug.dis_news_service.Entity.MorningBrief;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface MorningBriefRepository extends JpaRepository<MorningBrief, Long> {

    Optional<MorningBrief> findByBriefDate(LocalDate briefDate);

    Optional<MorningBrief> findFirstByOrderByBriefDateDesc();

    List<MorningBrief> findAllByOrderByBriefDateDesc(Pageable pageable);
}
