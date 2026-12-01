package project.plantly.domain.audit;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

import java.time.LocalDateTime;
import java.util.Objects;

// 감사 로그 한 행. 추가만 한다 — 수정 경로가 없고(@Immutable, setter 없음), 삭제는 보관 기간 정리(AuditLogPurger)뿐이다.
// 다른 테이블과 FK 를 두지 않는다: 회원·회사가 지워져도 기록은 남아야 한다.
//
// 스키마: 로컬·운영은 Flyway 마이그레이션(V1__init_schema)이 만들고, H2 테스트만 ddl-auto 가 만든다. 소유자/앱 계정
// 분리는 배포 준비 단계에서 한다(설계안 7절 A). 컬럼 길이를 바꾸면 새 마이그레이션도 같이 쓴다.
//
// 같은 회사에 대한 기록의 순서는 occurred_at(같은 밀리초에 겹칠 수 있음)이 아니라 id 로 본다(설계안 2절).
@Entity
@Getter
@Immutable
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "audit_log", indexes = {
        @Index(name = "ix_audit_log_actor", columnList = "actor_user_id, occurred_at"),
        @Index(name = "ix_audit_log_target", columnList = "target_type, target_id, occurred_at")
})
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "actor_type", nullable = false, length = 16)
    private AuditActorType actorType;

    @Column(name = "actor_user_id")
    private Long actorUserId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private AuditAction action;

    @Enumerated(EnumType.STRING)
    @Column(name = "target_type", length = 16)
    private AuditTargetType targetType;

    @Column(name = "target_id")
    private Long targetId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 8)
    private AuditResult result;

    @Column(name = "error_code", length = AuditEntry.ERROR_CODE_MAX_LENGTH)
    private String errorCode;

    @Column(length = AuditEntry.IP_MAX_LENGTH)
    private String ip;

    @Column(length = AuditDetail.MAX_LENGTH)
    private String detail;

    @Enumerated(EnumType.STRING)
    @Column(name = "retention_class", nullable = false, length = 16)
    private AuditRetentionClass retentionClass;

    private AuditLog(AuditEntry entry, LocalDateTime occurredAt) {
        this.occurredAt = Objects.requireNonNull(occurredAt, "occurredAt");
        this.actorType = entry.actor().type();
        this.actorUserId = entry.actor().userId();
        this.action = entry.action();
        this.targetType = entry.target().type();
        this.targetId = entry.target().id();
        this.result = entry.result();
        this.errorCode = entry.errorCode();
        this.ip = entry.ip();
        this.detail = entry.detail() == null ? null : entry.detail().value();
        // 분류는 행위자에서만 나온다 — 밖에서 따로 넣을 길이 없다.
        this.retentionClass = AuditRetentionClass.of(entry.actor().type());
    }

    public static AuditLog of(AuditEntry entry, LocalDateTime occurredAt) {
        return new AuditLog(Objects.requireNonNull(entry, "entry"), occurredAt);
    }
}
