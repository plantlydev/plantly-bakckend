package project.plantly.domain.audit;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;

public interface AuditLogRepository extends JpaRepository<AuditLog, Long> {

    // 보관 기간 정리. native 로 쓴다:
    //  - AuditLog 는 @Immutable 이라 Hibernate 가 JPQL 벌크 delete 를 경고하거나(버전에 따라) 막는다.
    //  - 운영 정리 배치 SQL(설계안 6절)과 같은 문장 모양을 유지한다.
    // cutoff 와 같은 시각의 행은 남긴다(엄격한 <).
    @Modifying
    @Query(value = "delete from audit_log where retention_class = :retentionClass and occurred_at < :cutoff",
            nativeQuery = true)
    int deleteOlderThan(@Param("retentionClass") String retentionClass, @Param("cutoff") LocalDateTime cutoff);
}
