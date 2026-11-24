package project.plantly.domain.audit;

// 감사 로그 행의 보관 분류. 기록 시점에 행에 저장하고, 보관 기간은 정리 시점에 설정(app.audit.retention.*)에서 읽는다.
// 분류를 행에 두는 이유: 운영의 외부 정리 배치가 action 목록이나 분류 규칙을 몰라도 retention_class 만 보고 지울 수 있다.
// 규칙은 of() 한 곳에만 있다. 분류를 추가하면 설정 키도 함께 추가해야 한다 — 빠지면 부팅이 실패한다(AuditRetentionProperties).
public enum AuditRetentionClass {
    ADMIN,
    MEMBER;

    // 관리자 행동이면 ADMIN, 회원·익명은 MEMBER.
    public static AuditRetentionClass of(AuditActorType actorType) {
        return actorType == AuditActorType.ADMIN ? ADMIN : MEMBER;
    }
}
