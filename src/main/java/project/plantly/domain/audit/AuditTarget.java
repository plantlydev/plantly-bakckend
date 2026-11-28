package project.plantly.domain.audit;

// 감사 대상. 대상이 없는 행동(로그인 등)은 none().
public record AuditTarget(AuditTargetType type, Long id) {

    private static final AuditTarget NONE = new AuditTarget(null, null);

    public AuditTarget {
        if ((type == null) != (id == null)) {
            throw new IllegalArgumentException("감사 대상은 종류와 id 가 함께 있거나 함께 없어야 한다");
        }
    }

    public static AuditTarget company(Long companyId) {
        return new AuditTarget(AuditTargetType.COMPANY, requireId(companyId));
    }

    public static AuditTarget user(Long userId) {
        return new AuditTarget(AuditTargetType.USER, requireId(userId));
    }

    public static AuditTarget none() {
        return NONE;
    }

    private static Long requireId(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("감사 대상 id 가 없다");
        }
        return id;
    }
}
