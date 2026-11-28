package project.plantly.domain.audit;

// 기록 시점의 행위자 역할. 보관 분류(AuditRetentionClass)의 입력이다.
public enum AuditActorType {
    USER,
    ADMIN,
    ANONYMOUS
}
