package project.plantly.domain.audit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Period;
import java.util.EnumMap;
import java.util.Map;

// 감사 로그 보관 기간: app.audit.retention.{admin|member}=기간 (2y, 3m, ISO P3M 등 java.time.Period 형식)
// 기간은 정리 시점에 읽는다(행에 만료일을 박지 않는다) — 기간을 바꾸면 이미 쌓인 행에도 바로 적용된다.
// 분류 하나라도 기간이 없거나 0·음수면 부팅을 실패시킨다. 분류를 추가하고 설정을 빠뜨리면 그 분류의 행이
// 영원히 지워지지 않는 사고를 막기 위해서다.
//
// 운영에서는 앱이 정리하지 않는다(AuditLogPurgeJob 은 local 프로파일 전용). 운영 기간의 정본은 외부 정리 배치의
// 파라미터다(설계안 6절) — 이 값을 바꿀 때 그쪽도 함께 바꾼다.
@ConfigurationProperties(prefix = "app.audit")
public record AuditRetentionProperties(Map<AuditRetentionClass, Period> retention) {

    public AuditRetentionProperties {
        Map<AuditRetentionClass, Period> copy = new EnumMap<>(AuditRetentionClass.class);
        if (retention != null) {
            copy.putAll(retention);
        }
        for (AuditRetentionClass retentionClass : AuditRetentionClass.values()) {
            Period period = copy.get(retentionClass);
            if (period == null || period.isZero() || period.isNegative()) {
                throw new IllegalStateException("감사 로그 보관 기간이 없거나 올바르지 않다: app.audit.retention."
                        + retentionClass.name().toLowerCase() + "=" + period);
            }
        }
        retention = Map.copyOf(copy);
    }

    public Period periodOf(AuditRetentionClass retentionClass) {
        return retention.get(retentionClass);
    }
}
