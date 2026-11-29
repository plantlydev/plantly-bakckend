package project.plantly.authTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import project.plantly.global.security.oauth2.SocialLoginErrorCode;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("소셜 로그인 실패 로그 - 제공자 응답·원인 메시지를 남기지 않는다")
class SocialLoginErrorLogTest {

    private static final String SECRET = "{\"email\":\"hong@secret.kr\"}";

    @Test
    @DisplayName("프레임워크가 던진 오류는 오류 코드만 남기고 description·메시지(제공자 응답 본문)는 버린다")
    void frameworkError() {
        OAuth2AuthenticationException e = new OAuth2AuthenticationException(
                new OAuth2Error("invalid_token_response", "An error occurred: 401 Unauthorized: " + SECRET, null),
                "An error occurred: 401 Unauthorized: " + SECRET);

        assertThat(SocialLoginErrorCode.describeForLog(e))
                .startsWith("error=invalid_token_response ")
                .contains(OAuth2AuthenticationException.class.getName())
                .doesNotContain("hong@secret.kr");
    }

    @Test
    @DisplayName("우리가 던진 코드는 우리가 쓴 description 을 남긴다")
    void ourError() {
        OAuth2AuthenticationException e = SocialLoginErrorCode.SOCIAL_LOGIN_FAILED.exception("구글 이메일이 확인되지 않은 계정이다");

        assertThat(SocialLoginErrorCode.describeForLog(e))
                .startsWith("error=SOCIAL_LOGIN_FAILED description=구글 이메일이 확인되지 않은 계정이다 ");
    }

    @Test
    @DisplayName("사용자 정보 처리 중 난 다른 예외(원인 메시지를 옮겨 온다)는 클래스 요약만 남긴다")
    void internalError() {
        InternalAuthenticationServiceException e = new InternalAuthenticationServiceException(
                "Failing row contains (hong@secret.kr)", new IllegalStateException("Failing row contains (hong@secret.kr)"));

        assertThat(SocialLoginErrorCode.describeForLog(e))
                .contains(InternalAuthenticationServiceException.class.getName())
                .contains("rootCause=" + IllegalStateException.class.getName())
                .doesNotContain("hong@secret.kr");
    }
}
