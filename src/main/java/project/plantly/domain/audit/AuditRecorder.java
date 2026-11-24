package project.plantly.domain.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.sql.SQLException;
import java.time.LocalDateTime;

// 감사 로그를 남기는 유일한 입구. 서비스·핸들러가 명시적으로 부른다(AOP 없음). 두 갈래다(설계안 4절).
//
//  record(...)              — DB 변경 성공·관리자 개인정보 조회. 호출자의 트랜잭션 안에서만(MANDATORY).
//                             기록이 실패하면 본 작업도 실패한다(fail-closed). 롤백되면 기록도 없다 = SUCCESS 는 커밋된 것만.
//  recordIndependently(...) — 로그인·로그아웃·거절 같은 독립 이벤트. 트랜잭션 없이 별도 빈(AuditIndependentWriter)의
//                             새 트랜잭션으로 저장하고, 본문·커밋 예외를 모두 삼킨다. 기록 실패가 본 흐름을 깨지 않는다.
//                             커넥션을 하나 더 쓰므로 트랜잭션 밖(보안·예외 핸들러)에서 부르는 것을 원칙으로 한다.
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditRecorder {

    // 원인 체인을 따라갈 최대 깊이(순환 방지).
    private static final int MAX_CAUSE_DEPTH = 20;

    private final AuditLogRepository auditLogRepository;
    private final AuditIndependentWriter independentWriter;

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(AuditAction action, AuditTarget target) {
        record(action, target, null);
    }

    // 행위자는 현재 SecurityContext, IP 는 현재 요청에서 읽는다. 결과는 항상 SUCCESS 다.
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(AuditAction action, AuditTarget target, AuditDetail detail) {
        AuditEntry entry = AuditEntry.success(AuditActor.current(), action, target, currentRequestIp(), detail);
        auditLogRepository.save(AuditLog.of(entry, LocalDateTime.now()));
    }

    // 트랜잭션을 걸지 않는다. writer 프록시가 반환할 때는 커밋까지 끝났으므로 여기의 catch 가 커밋 예외도 잡는다.
    // 잡는 범위는 RuntimeException 까지다(Error 는 삼키지 않는다). 실패한 기록은 재시도하지 않고 잃는다.
    //
    // 로그에 예외 객체를 넘기지 않는다: Postgres 제약 위반 메시지는 "Failing row contains (...)" 로 실패한 행 전체
    // (IP·정보주체 id 등)를 담고, 예외를 넘기면 원인 체인의 메시지까지 찍힌다. 클래스 이름과 SQLState(5자리 표준 코드)만 남긴다.
    public void recordIndependently(AuditEntry entry) {
        try {
            independentWriter.write(entry);
        } catch (RuntimeException e) {
            log.error("감사 기록 실패: action={}, target={}:{}, exception={}, rootCause={}, sqlState={}",
                    entry.action(), entry.target().type(), entry.target().id(),
                    e.getClass().getSimpleName(),
                    NestedExceptionUtils.getMostSpecificCause(e).getClass().getSimpleName(),
                    sqlStateOf(e));
        }
    }

    // 요청 밖(정기 작업 등)이면 null.
    private static String currentRequestIp() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            return attributes.getRequest().getRemoteAddr();
        }
        return null;
    }

    private static String sqlStateOf(Throwable e) {
        Throwable current = e;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof SQLException sqlException && sqlException.getSQLState() != null) {
                return sqlException.getSQLState();
            }
            current = current.getCause();
        }
        return null;
    }
}
