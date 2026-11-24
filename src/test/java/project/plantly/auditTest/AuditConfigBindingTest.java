package project.plantly.auditTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import project.plantly.domain.audit.AuditConfig;
import project.plantly.domain.audit.AuditLogPurgeJob;
import project.plantly.domain.audit.AuditLogPurger;
import project.plantly.domain.audit.AuditRetentionClass;
import project.plantly.domain.audit.AuditRetentionProperties;

import java.time.LocalDateTime;
import java.time.Period;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

// 보관 기간 설정의 바인딩·기동 검증, 정리 작업 빈의 프로파일 조건. 전체 앱을 띄우지 않고 필요한 설정만 올린다.
class AuditConfigBindingTest {

    private final ApplicationContextRunner propertiesRunner = new ApplicationContextRunner()
            .withUserConfiguration(AuditConfig.class);

    @Test
    @DisplayName("소문자 키와 2y·3m 형식이 분류별 기간으로 바인딩된다")
    void bindsSimplePeriods() {
        propertiesRunner
                .withPropertyValues("app.audit.retention.admin=2y", "app.audit.retention.member=3m")
                .run(context -> {
                    AuditRetentionProperties properties = context.getBean(AuditRetentionProperties.class);
                    assertThat(properties.periodOf(AuditRetentionClass.ADMIN)).isEqualTo(Period.ofYears(2));
                    assertThat(properties.periodOf(AuditRetentionClass.MEMBER)).isEqualTo(Period.ofMonths(3));
                });
    }

    @Test
    @DisplayName("ISO 형식(P6M)도 받는다")
    void bindsIsoPeriod() {
        propertiesRunner
                .withPropertyValues("app.audit.retention.admin=P2Y", "app.audit.retention.member=P6M")
                .run(context -> assertThat(context.getBean(AuditRetentionProperties.class)
                        .periodOf(AuditRetentionClass.MEMBER)).isEqualTo(Period.ofMonths(6)));
    }

    @Test
    @DisplayName("분류 하나라도 기간이 없으면 기동이 실패한다")
    void missingClassFailsStartup() {
        propertiesRunner
                .withPropertyValues("app.audit.retention.admin=2y")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .hasMessageContaining("app.audit.retention.member");
                });
    }

    @Test
    @DisplayName("기간이 0 이면 기동이 실패한다")
    void zeroPeriodFailsStartup() {
        propertiesRunner
                .withPropertyValues("app.audit.retention.admin=2y", "app.audit.retention.member=0d")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("기간이 음수면 기동이 실패한다")
    void negativePeriodFailsStartup() {
        propertiesRunner
                .withPropertyValues("app.audit.retention.admin=-1y", "app.audit.retention.member=3m")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .hasMessageContaining("app.audit.retention.admin");
                });
    }

    private final ApplicationContextRunner jobRunner = new ApplicationContextRunner()
            .withBean(AuditLogPurger.class, () -> mock(AuditLogPurger.class))
            .withUserConfiguration(AuditLogPurgeJob.class);

    @Test
    @DisplayName("정리 작업 빈은 local 프로파일에서만 생기고, 돌면 정리를 부른다")
    void purgeJobExistsOnlyInLocalProfile() {
        jobRunner
                .withPropertyValues("spring.profiles.active=local")
                .run(context -> {
                    assertThat(context).hasSingleBean(AuditLogPurgeJob.class);
                    context.getBean(AuditLogPurgeJob.class).purge();
                    verify(context.getBean(AuditLogPurger.class)).purge(any(LocalDateTime.class));
                });

        jobRunner
                .withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(AuditLogPurgeJob.class));

        jobRunner.run(context -> assertThat(context).doesNotHaveBean(AuditLogPurgeJob.class));
    }
}
