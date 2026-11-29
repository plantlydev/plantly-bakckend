package project.plantly.global.security.oauth2;

import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import project.plantly.global.logging.RedactedThrowable;

// 소셜 로그인이 실패했을 때 프론트로 넘기는 코드. 실패 핸들러가 {프론트}/login?error={상수명} 으로 보낸다.
// 프론트는 문구가 아니라 이 상수명으로 안내를 고른다(ErrorCode 상수명을 계약으로 쓰는 기존 규칙과 같다).
public enum SocialLoginErrorCode {

    // 연결도, 같은 이메일의 회원도 없다. 이 코드로는 로그인 화면에 가지 않는다 — 실패 핸들러가 가입 대기 정보를
    // 세션에 담고 {프론트}/signup/social 로 보낸다(SocialSignupRequiredException 이 이 코드를 단다).
    SIGNUP_REQUIRED,
    // 연결된 회원이 정지·탈퇴 상태다. 자체 로그인의 UserErrorCode.ACCOUNT_SUSPENDED 와 같은 이름이다.
    ACCOUNT_SUSPENDED,
    // 연결 없이 같은 이메일의 회원이 이미 있다. 기존 방식으로 로그인하라고 안내한다.
    EMAIL_IN_USE,
    // 이 소셜 계정은 탈퇴 후 재가입 제한 기간(24시간) 안이다. 기간이 지난 뒤 다시 시도하라고 안내한다.
    REJOIN_RESTRICTED,
    // 그 밖의 전부: 사용자가 제공자 화면에서 취소함, 토큰·사용자 정보 호출 실패, 응답에 필수 값이 없음 등.
    SOCIAL_LOGIN_FAILED;

    // description 은 실패 로그에 그대로 남는다(describeForLog) — 고정 문구·식별자만 넣고 프로필 값(이메일·이름 등)은 넣지 않는다.
    public OAuth2AuthenticationException exception(String description) {
        return new OAuth2AuthenticationException(new OAuth2Error(name(), description, null), description);
    }

    // 우리가 던진 코드면 그대로, 프레임워크·제공자가 던진 오류(access_denied, invalid_token_response …)면 SOCIAL_LOGIN_FAILED.
    public static SocialLoginErrorCode from(AuthenticationException exception) {
        if (exception instanceof OAuth2AuthenticationException oauth2Exception) {
            String errorCode = oauth2Exception.getError().getErrorCode();
            for (SocialLoginErrorCode code : values()) {
                if (code.name().equals(errorCode)) {
                    return code;
                }
            }
        }
        return SOCIAL_LOGIN_FAILED;
    }

    // 실패 로그용 한 줄. 예외 메시지는 쓰지 않는다 — 프레임워크가 던진 오류(invalid_token_response 등)의 메시지·
    // description 에는 제공자 응답 본문이 붙고, 사용자 정보 조회 중 난 다른 예외(InternalAuthenticationServiceException)는
    // 원인 메시지를 그대로 옮겨 온다. 남기는 것: OAuth2 오류 코드(RFC 의 고정 토큰이거나 이 enum 이름), 우리가 쓴
    // description(이 enum 의 코드일 때만 — 위 exception 주석의 규칙으로 값이 없다), 예외 클래스 요약.
    public static String describeForLog(AuthenticationException exception) {
        StringBuilder line = new StringBuilder();
        if (exception instanceof OAuth2AuthenticationException oauth2Exception) {
            OAuth2Error error = oauth2Exception.getError();
            line.append("error=").append(error.getErrorCode());
            if (isOurs(error.getErrorCode()) && error.getDescription() != null) {
                line.append(" description=").append(error.getDescription());
            }
            line.append(' ');
        }
        return line.append(RedactedThrowable.summaryOf(exception)).toString();
    }

    private static boolean isOurs(String errorCode) {
        for (SocialLoginErrorCode code : values()) {
            if (code.name().equals(errorCode)) {
                return true;
            }
        }
        return false;
    }
}
