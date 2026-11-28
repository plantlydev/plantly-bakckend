package project.plantly.domain.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

// 로컬 전용 감사 로그 정리 작업. 운영은 앱이 아니라 별도 정리 계정의 외부 배치(EventBridge Scheduler)가 지운다
// — 운영 앱 계정에는 audit_log DELETE 권한을 주지 않는다(설계안 6절).
//
// 켜는 조건을 프로파일로 둔 이유: application-local.properties 는 gitignore 라 거기에 플래그를 두면 커밋되지 않는다.
// 프로파일 조건은 코드로 커밋되고, 운영·테스트에선 빈 자체가 없다. 테스트는 AuditLogPurger.purge(now) 를 직접 부른다.
@Slf4j
@Profile("local")
@Component
@RequiredArgsConstructor
public class AuditLogPurgeJob {

    private final AuditLogPurger purger;

    @Scheduled(cron = "${app.audit.purge-cron:0 30 4 * * *}")
    public void purge() {
        log.info("보관 기간이 지난 감사 로그를 지웠다: {}", purger.purge(LocalDateTime.now()));
    }
}
