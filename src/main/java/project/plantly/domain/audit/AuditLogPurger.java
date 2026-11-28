package project.plantly.domain.audit;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.Map;

// 보관 기간이 지난 감사 로그를 분류별로 지운다. cutoff = now - 기간(달력 기준). 삭제는 멱등이다.
// 운영 외부 배치의 SQL(설계안 6절)과 같은 규칙이다 — 규칙을 바꾸면 그쪽 문서도 맞춘다.
@Component
@RequiredArgsConstructor
public class AuditLogPurger {

    private final AuditLogRepository auditLogRepository;
    private final AuditRetentionProperties properties;

    @Transactional
    public Map<AuditRetentionClass, Integer> purge(LocalDateTime now) {
        Map<AuditRetentionClass, Integer> deleted = new EnumMap<>(AuditRetentionClass.class);
        for (AuditRetentionClass retentionClass : AuditRetentionClass.values()) {
            LocalDateTime cutoff = now.minus(properties.periodOf(retentionClass));
            deleted.put(retentionClass, auditLogRepository.deleteOlderThan(retentionClass.name(), cutoff));
        }
        return deleted;
    }
}
