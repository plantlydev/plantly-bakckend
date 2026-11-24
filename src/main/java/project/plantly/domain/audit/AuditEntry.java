package project.plantly.domain.audit;

import java.util.Objects;

// 감사 기록 한 건의 입력. 독립 기록(AuditRecorder.recordIndependently)은 호출자가 이것을 직접 만든다.
// errorCode 는 ErrorCode 상수명이다. SUCCESS 면 없고, FAILURE 면 반드시 있다.
// ip·detail 은 개인정보라 toString 에서 뺀다(record 기본 toString 은 모든 컴포넌트를 찍는다).
public record AuditEntry(
        AuditActor actor,
        AuditAction action,
        AuditTarget target,
        AuditResult result,
        String errorCode,
        String ip,
        AuditDetail detail
) {

    public static final int ERROR_CODE_MAX_LENGTH = 64;
    public static final int IP_MAX_LENGTH = 45;

    public AuditEntry {
        Objects.requireNonNull(actor, "actor");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(result, "result");
        if (result == AuditResult.SUCCESS && errorCode != null) {
            throw new IllegalArgumentException("성공 기록에는 errorCode 가 없다: action=" + action);
        }
        if (result == AuditResult.FAILURE && (errorCode == null || errorCode.isBlank())) {
            throw new IllegalArgumentException("실패 기록에는 errorCode 가 있어야 한다: action=" + action);
        }
        if (errorCode != null && errorCode.length() > ERROR_CODE_MAX_LENGTH) {
            throw new IllegalArgumentException("errorCode 가 너무 길다: action=" + action);
        }
        if (ip != null && ip.length() > IP_MAX_LENGTH) {
            throw new IllegalArgumentException("ip 가 너무 길다: action=" + action);
        }
    }

    public static AuditEntry success(AuditActor actor, AuditAction action, AuditTarget target,
                                     String ip, AuditDetail detail) {
        return new AuditEntry(actor, action, target, AuditResult.SUCCESS, null, ip, detail);
    }

    public static AuditEntry failure(AuditActor actor, AuditAction action, AuditTarget target, String errorCode,
                                     String ip, AuditDetail detail) {
        return new AuditEntry(actor, action, target, AuditResult.FAILURE, errorCode, ip, detail);
    }

    @Override
    public String toString() {
        return "AuditEntry[action=" + action + ", target=" + target + ", result=" + result + "]";
    }
}
