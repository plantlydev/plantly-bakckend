package project.plantly.auditTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import project.plantly.AcceptanceTest;
import project.plantly.domain.audit.*;

import java.time.LocalDateTime;
import java.time.Period;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

// 보관 기간 정리: 분류별 cutoff 경계, 분류가 섞인 경우, 설정 변경이 기존 행에 바로 적용되는지.
// 기본 기간은 관리자 2년, 회원 3개월(application.properties).
class AuditLogPurgerTest extends AcceptanceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 24, 4, 30);
    private static final LocalDateTime ADMIN_CUTOFF = NOW.minusYears(2);   // 2024-11-24 04:30
    private static final LocalDateTime MEMBER_CUTOFF = NOW.minusMonths(3); // 2026-08-24 04:30

    @Autowired
    private AuditLogPurger purger;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ApplicationContext applicationContext;

    @Test
    @DisplayName("관리자 행: cutoff 하루 전은 지우고, cutoff 하루 뒤와 cutoff 정각은 남긴다")
    void adminBoundary() {
        Long expired = saveAdminRow(ADMIN_CUTOFF.minusDays(1));
        Long kept = saveAdminRow(ADMIN_CUTOFF.plusDays(1));
        Long exact = saveAdminRow(ADMIN_CUTOFF);

        Map<AuditRetentionClass, Integer> deleted = purger.purge(NOW);

        assertThat(deleted).containsEntry(AuditRetentionClass.ADMIN, 1).containsEntry(AuditRetentionClass.MEMBER, 0);
        assertThat(auditLogRepository.existsById(expired)).isFalse();
        assertThat(auditLogRepository.existsById(kept)).isTrue();
        assertThat(auditLogRepository.existsById(exact)).isTrue();
    }

    @Test
    @DisplayName("회원 행: cutoff 하루 전은 지우고, cutoff 하루 뒤와 cutoff 정각은 남긴다 — 익명 행도 같은 분류")
    void memberBoundary() {
        Long expired = saveMemberRow(MEMBER_CUTOFF.minusDays(1));
        Long expiredAnonymous = saveRow(AuditActor.anonymous(), MEMBER_CUTOFF.minusDays(1));
        Long kept = saveMemberRow(MEMBER_CUTOFF.plusDays(1));
        Long exact = saveMemberRow(MEMBER_CUTOFF);

        Map<AuditRetentionClass, Integer> deleted = purger.purge(NOW);

        assertThat(deleted).containsEntry(AuditRetentionClass.MEMBER, 2).containsEntry(AuditRetentionClass.ADMIN, 0);
        assertThat(auditLogRepository.existsById(expired)).isFalse();
        assertThat(auditLogRepository.existsById(expiredAnonymous)).isFalse();
        assertThat(auditLogRepository.existsById(kept)).isTrue();
        assertThat(auditLogRepository.existsById(exact)).isTrue();
    }

    @Test
    @DisplayName("같은 시각의 관리자 행과 회원 행이 섞여 있으면 회원 행만 지운다")
    void sameDateMixedRows() {
        LocalDateTime sameTime = NOW.minusMonths(6);
        Long adminRow = saveAdminRow(sameTime);
        Long memberRow = saveMemberRow(sameTime);

        purger.purge(NOW);

        assertThat(auditLogRepository.existsById(adminRow)).isTrue();
        assertThat(auditLogRepository.existsById(memberRow)).isFalse();
    }

    @Test
    @DisplayName("회원 기간을 3개월에서 6개월로 바꾸면 이미 쌓인 행에도 새 기간이 적용된다")
    void changedPeriodAppliesToExistingRows() {
        Long fourMonthsOld = saveMemberRow(NOW.minusMonths(4));
        Long sevenMonthsOld = saveMemberRow(NOW.minusMonths(7));
        AuditLogPurger sixMonthPurger = new AuditLogPurger(auditLogRepository, new AuditRetentionProperties(Map.of(
                AuditRetentionClass.ADMIN, Period.ofYears(2),
                AuditRetentionClass.MEMBER, Period.ofMonths(6))));

        // 직접 만든 인스턴스는 트랜잭션 프록시가 없어 벌크 DELETE 용 트랜잭션을 감싼다.
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> sixMonthPurger.purge(NOW));

        assertThat(auditLogRepository.existsById(fourMonthsOld)).isTrue();   // 3개월이었다면 지워졌을 행
        assertThat(auditLogRepository.existsById(sevenMonthsOld)).isFalse();
    }

    @Test
    @DisplayName("정리할 행이 없으면 분류별 0건이고, 다시 돌려도 결과가 같다(멱등)")
    void idempotent() {
        saveMemberRow(MEMBER_CUTOFF.minusDays(1));

        assertThat(purger.purge(NOW)).containsEntry(AuditRetentionClass.MEMBER, 1);
        assertThat(purger.purge(NOW))
                .containsEntry(AuditRetentionClass.MEMBER, 0)
                .containsEntry(AuditRetentionClass.ADMIN, 0);
    }

    @Test
    @DisplayName("test 프로파일에는 정리 작업 빈이 없다 — 앱 안 정리는 local 전용")
    void noPurgeJobInTestProfile() {
        assertThat(applicationContext.getBeanNamesForType(AuditLogPurgeJob.class)).isEmpty();
    }

    private Long saveAdminRow(LocalDateTime occurredAt) {
        return saveRow(new AuditActor(AuditActorType.ADMIN, 1L), occurredAt);
    }

    private Long saveMemberRow(LocalDateTime occurredAt) {
        return saveRow(new AuditActor(AuditActorType.USER, 2L), occurredAt);
    }

    private Long saveRow(AuditActor actor, LocalDateTime occurredAt) {
        AuditEntry entry = AuditEntry.success(actor, AuditAction.COMPANY_UPDATE, AuditTarget.company(10L), null, null);
        return auditLogRepository.save(AuditLog.of(entry, occurredAt)).getId();
    }
}
