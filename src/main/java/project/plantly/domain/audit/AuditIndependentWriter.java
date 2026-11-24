package project.plantly.domain.audit;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

// 독립 기록의 트랜잭션 담당. 저장만 하고 예외를 잡지 않는다 — 예외 처리는 AuditRecorder.recordIndependently 가 한다.
//
// 빈을 나눈 이유: 커밋은 메서드 본문이 끝난 뒤 트랜잭션 프록시에서 일어난다. 이 메서드 안에서 try/catch 하면 커밋 중
// 예외(DB 오류, rollback-only 로 인한 UnexpectedRollbackException)를 못 잡는다. 프록시 바깥(다른 빈)에서 부르면
// 본문 예외와 커밋 예외가 모두 호출 지점으로 나온다. 같은 클래스 안에서 부르면 프록시를 거치지 않아 REQUIRES_NEW 가
// 적용되지 않는다(설계안 4절).
@Component
@RequiredArgsConstructor
public class AuditIndependentWriter {

    private final AuditLogRepository auditLogRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void write(AuditEntry entry) {
        auditLogRepository.save(AuditLog.of(entry, LocalDateTime.now()));
    }
}
