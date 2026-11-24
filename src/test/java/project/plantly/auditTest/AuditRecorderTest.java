package project.plantly.auditTest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import project.plantly.AcceptanceTest;
import project.plantly.domain.audit.*;
import project.plantly.domain.user.enums.UserRole;

import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 기록의 두 갈래(같은 트랜잭션 / 독립 트랜잭션)와 저장되는 값. 실제 DB(H2)로 확인한다.
// 새 컨텍스트를 만들지 않으려고 인수 테스트 기반 클래스를 쓴다(설정이 같은 컨텍스트를 공유).
@ExtendWith(OutputCaptureExtension.class)
class AuditRecorderTest extends AcceptanceTest {

    // 실패 로그에 새면 안 되는 값. 커밋 실패 예외 메시지에 일부러 넣는다(Postgres 의 "Failing row contains" 흉내).
    private static final String SECRET_IP = "203.0.113.7";
    private static final long SECRET_SUBJECT_ID = 987654321L;

    @Autowired
    private AuditRecorder recorder;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private AuditRetentionProperties retentionProperties;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    // ---- 같은 트랜잭션(MANDATORY) ----

    @Test
    @DisplayName("record 를 트랜잭션 밖에서 부르면 예외 — 감사 없이 커밋되는 변경을 막는다")
    void recordRequiresTransaction() {
        assertThatThrownBy(() -> recorder.record(AuditAction.COMPANY_UPDATE, AuditTarget.company(1L)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(auditLogRepository.count()).isZero();
    }

    @Test
    @DisplayName("바깥 트랜잭션이 롤백되면 record 행도 없다 — SUCCESS 는 커밋된 변경만 뜻한다")
    void recordRollsBackWithCaller() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            recorder.record(AuditAction.COMPANY_UPDATE, AuditTarget.company(1L));
            status.setRollbackOnly();
        });

        assertThat(auditLogRepository.count()).isZero();
    }

    @Test
    @DisplayName("record 는 현재 행위자·요청 IP·대상·detail 을 SUCCESS 로 남긴다 — 관리자 행은 ADMIN 분류")
    void recordStoresActorAndRequestIp() {
        SecurityContextHolder.getContext().setAuthentication(AuditValueTest.authenticationOf(7L, UserRole.ADMIN));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        inTransaction(() -> recorder.record(AuditAction.ADMIN_USER_LIST_VIEW, AuditTarget.none(),
                AuditDetail.subjectIds(List.of(12L, 15L))));

        assertThat(auditLogRepository.findAll()).singleElement().satisfies(row -> {
            assertThat(row.getOccurredAt()).isNotNull();
            assertThat(row.getActorType()).isEqualTo(AuditActorType.ADMIN);
            assertThat(row.getActorUserId()).isEqualTo(7L);
            assertThat(row.getAction()).isEqualTo(AuditAction.ADMIN_USER_LIST_VIEW);
            assertThat(row.getTargetType()).isNull();
            assertThat(row.getTargetId()).isNull();
            assertThat(row.getResult()).isEqualTo(AuditResult.SUCCESS);
            assertThat(row.getErrorCode()).isNull();
            assertThat(row.getIp()).isEqualTo("198.51.100.1");
            assertThat(row.getDetail()).isEqualTo("ids=12,15");
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.ADMIN);
        });
    }

    @Test
    @DisplayName("회원 행은 USER·MEMBER, 로그인 전 행은 ANONYMOUS·MEMBER 에 회원 id 가 없다 — 요청 밖이면 IP 도 없다")
    void memberAndAnonymousRowsAreMemberClass() {
        SecurityContextHolder.getContext().setAuthentication(AuditValueTest.authenticationOf(15L, UserRole.MEMBER));
        inTransaction(() -> recorder.record(AuditAction.COMPANY_UPDATE, AuditTarget.company(120L)));
        SecurityContextHolder.clearContext();
        inTransaction(() -> recorder.record(AuditAction.SIGNUP, AuditTarget.none()));

        List<AuditLog> rows = auditLogRepository.findAll(org.springframework.data.domain.Sort.by("id"));
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).satisfies(row -> {
            assertThat(row.getActorType()).isEqualTo(AuditActorType.USER);
            assertThat(row.getActorUserId()).isEqualTo(15L);
            assertThat(row.getTargetType()).isEqualTo(AuditTargetType.COMPANY);
            assertThat(row.getTargetId()).isEqualTo(120L);
            assertThat(row.getDetail()).isNull();
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.MEMBER);
        });
        assertThat(rows.get(1)).satisfies(row -> {
            assertThat(row.getActorType()).isEqualTo(AuditActorType.ANONYMOUS);
            assertThat(row.getActorUserId()).isNull();
            assertThat(row.getIp()).isNull();
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.MEMBER);
        });
    }

    // ---- 독립 트랜잭션(REQUIRES_NEW) ----

    @Test
    @DisplayName("바깥 트랜잭션이 롤백돼도 recordIndependently 행은 남는다 — REQUIRES_NEW 가 프록시를 탄다")
    void independentRecordSurvivesCallerRollback() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            recorder.recordIndependently(AuditEntry.failure(AuditActor.anonymous(), AuditAction.LOGIN_REJECTED,
                    AuditTarget.none(), "ACCOUNT_SUSPENDED", "192.0.2.1", null));
            status.setRollbackOnly();
        });

        assertThat(auditLogRepository.findAll()).singleElement().satisfies(row -> {
            assertThat(row.getAction()).isEqualTo(AuditAction.LOGIN_REJECTED);
            assertThat(row.getResult()).isEqualTo(AuditResult.FAILURE);
            assertThat(row.getErrorCode()).isEqualTo("ACCOUNT_SUSPENDED");
            assertThat(row.getIp()).isEqualTo("192.0.2.1");
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.MEMBER);
        });
    }

    @Test
    @DisplayName("독립 기록의 커밋이 실패해도 호출자에게 예외가 가지 않고, 행은 롤백된다 — 로그엔 예외 메시지를 남기지 않는다")
    void independentCommitFailureIsSwallowed(CapturedOutput output) {
        AuditRecorder recorderWithFailingCommit = new AuditRecorder(auditLogRepository,
                new CommitFailingWriter(auditLogRepository, transactionManager));

        assertThatCode(() -> recorderWithFailingCommit.recordIndependently(sensitiveEntry())).doesNotThrowAnyException();

        assertThat(auditLogRepository.count()).isZero();
        assertThat(output.getAll())
                .contains("감사 기록 실패: action=ADMIN_USER_LIST_VIEW", "exception=IllegalStateException")
                .doesNotContain(SECRET_IP)
                .doesNotContain(String.valueOf(SECRET_SUBJECT_ID));
    }

    @Test
    @DisplayName("저장 중 DB 예외는 클래스 이름과 SQLState 만 로그에 남는다 — 원인 체인의 메시지는 남지 않는다")
    void independentDbFailureLogsOnlyClassAndSqlState(CapturedOutput output) {
        AuditRecorder recorderWithFailingDb = new AuditRecorder(auditLogRepository, new AuditIndependentWriter(auditLogRepository) {
            @Override
            public void write(AuditEntry entry) {
                throw new DataIntegrityViolationException("could not execute statement",
                        new SQLException(failingRowMessage(), "23502"));
            }
        });

        assertThatCode(() -> recorderWithFailingDb.recordIndependently(sensitiveEntry())).doesNotThrowAnyException();

        assertThat(output.getAll())
                .contains("exception=DataIntegrityViolationException", "rootCause=SQLException", "sqlState=23502")
                .doesNotContain(SECRET_IP)
                .doesNotContain(String.valueOf(SECRET_SUBJECT_ID));
    }

    @Test
    @DisplayName("기본 보관 기간은 관리자 2년, 회원 3개월이다")
    void defaultRetentionPeriods() {
        assertThat(retentionProperties.periodOf(AuditRetentionClass.ADMIN)).isEqualTo(java.time.Period.ofYears(2));
        assertThat(retentionProperties.periodOf(AuditRetentionClass.MEMBER)).isEqualTo(java.time.Period.ofMonths(3));
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
    }

    private static AuditEntry sensitiveEntry() {
        return AuditEntry.success(new AuditActor(AuditActorType.ADMIN, 1L), AuditAction.ADMIN_USER_LIST_VIEW,
                AuditTarget.none(), SECRET_IP, AuditDetail.subjectIds(List.of(SECRET_SUBJECT_ID)));
    }

    private static String failingRowMessage() {
        return "ERROR: null value violates not-null constraint. Detail: Failing row contains ("
                + SECRET_IP + ", ids=" + SECRET_SUBJECT_ID + ")";
    }

    // 본문은 정상으로 끝나고 커밋 단계(beforeCommit)에서만 실패하는 writer. 실제 writer 처럼 새 트랜잭션에서 저장하고,
    // 커밋 예외가 write() 바깥(= recordIndependently 의 catch)으로 나온다.
    static class CommitFailingWriter extends AuditIndependentWriter {

        private final TransactionTemplate requiresNew;

        CommitFailingWriter(AuditLogRepository repository, PlatformTransactionManager transactionManager) {
            super(repository);
            this.requiresNew = new TransactionTemplate(transactionManager);
            this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }

        @Override
        public void write(AuditEntry entry) {
            requiresNew.executeWithoutResult(status -> {
                super.write(entry);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        throw new IllegalStateException(failingRowMessage());
                    }
                });
            });
        }
    }
}
