package project.plantly.domain.user.enums;

import project.plantly.domain.auth.social.SocialProvider;

// 가입 경로. 저장하지 않고 소셜 연결(social_account)에서 도출한다 — 관리자 회원 상세에 보인다.
//  - 소셜 연결이 있으면 그 제공자, 없으면 자체 가입(EMAIL).
//  - 탈퇴 회원은 연결 행이 지워져 알 수 없으므로 값을 두지 않는다(null) — 도출하는 쪽(UserService)이 거른다.
public enum SignupMethod {
    EMAIL,
    NAVER,
    GOOGLE;

    // 제공자가 늘면 컴파일 오류로 드러나도록 switch 로 잇는다.
    public static SignupMethod of(SocialProvider provider) {
        return switch (provider) {
            case NAVER -> NAVER;
            case GOOGLE -> GOOGLE;
        };
    }
}
