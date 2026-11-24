package project.plantly.domain.audit;

// 감사 로그에 남기는 행동. DB 에는 상수명(문자열)으로 저장한다(최대 40자).
// 같은 행동을 관리자·회원이 함께 쓰는 경우(COMPANY_CREATE 등)는 actor_type 으로 나눈다.
// 어디서 기록하는지는 설계안(reviews/2026-11-23-감사로그-1차배포-최종설계안.md) 2절 표를 따른다.
public enum AuditAction {

    // 회사 변경 — 관리자·회원 공용
    COMPANY_CREATE,
    COMPANY_UPDATE,
    COMPANY_VISIBILITY_CHANGE,
    COMPANY_DELETE,

    // 회사 변경 — 관리자 전용
    COMPANY_RESTORE,
    COMPANY_FLAGS_CHANGE,
    COMPANY_VERIFICATION_REVOKE,

    // 관리자의 개인정보 조회
    ADMIN_USER_LIST_VIEW,
    ADMIN_USER_VIEW,
    ADMIN_COMPANY_VIEW,

    // 회사 변경 — 회원 전용
    BUSINESS_REVERIFY,

    // 계정
    SIGNUP,
    LOGIN,
    LOGIN_REJECTED,
    LOGOUT,
    WITHDRAWAL,
    WITHDRAWAL_REAUTH_FAILED,

    // 보안
    ACCESS_DENIED
}
