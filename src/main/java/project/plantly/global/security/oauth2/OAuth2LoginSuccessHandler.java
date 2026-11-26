package project.plantly.global.security.oauth2;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.stereotype.Component;
import project.plantly.domain.audit.AuthEventAuditor;
import project.plantly.global.security.oauth2.WithdrawalReauthStore.WithdrawalReauth;

import java.io.IOException;
import java.util.Optional;

// 소셜 로그인 성공 → 프론트 첫 화면으로 보낸다.
// 세션 고정 방지(세션 ID 교체), CSRF 토큰 교체, 인증 정보의 세션 저장은 이 핸들러보다 먼저 필터가 끝낸다.
// 로그인 전에 보던 화면(next)으로 돌려보내는 건 프론트가 한다(sessionStorage).
//
// 단, 이 콜백이 탈퇴 전용 인가 요청(WithdrawalAuthorization)에서 왔으면 로그인이 아니라 탈퇴 본인 확인이다
// → WithdrawalReauthHandler. 세션에 탈퇴 의도가 있다는 것만으로는 탈퇴로 처리하지 않는다.
// 감사: 일반 로그인만 LOGIN 으로 남긴다. 탈퇴 본인 확인은 로그인이 아니라 WithdrawalReauthHandler 가 따로 남긴다.
@Component
public class OAuth2LoginSuccessHandler extends SimpleUrlAuthenticationSuccessHandler {

    private final WithdrawalReauthStore withdrawalReauthStore;
    private final WithdrawalReauthHandler withdrawalReauthHandler;
    private final AuthEventAuditor authEventAuditor;

    public OAuth2LoginSuccessHandler(@Value("${app.frontend.base-url}") String frontendBaseUrl,
                                     WithdrawalReauthStore withdrawalReauthStore,
                                     WithdrawalReauthHandler withdrawalReauthHandler,
                                     AuthEventAuditor authEventAuditor) {
        super(frontendBaseUrl + "/");
        setAlwaysUseDefaultTargetUrl(true);
        this.withdrawalReauthStore = withdrawalReauthStore;
        this.withdrawalReauthHandler = withdrawalReauthHandler;
        this.authEventAuditor = authEventAuditor;
    }

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
                                        Authentication authentication) throws IOException, ServletException {
        Optional<String> withdrawalNonce = WithdrawalAuthorization.callbackNonce(request);
        if (withdrawalNonce.isPresent()) {
            Optional<WithdrawalReauth> reauth = withdrawalReauthStore.take(request, withdrawalNonce.get());
            withdrawalReauthHandler.onSuccess(request, response, authentication, reauth.orElse(null));
            return;
        }
        authEventAuditor.login(request, authentication);
        super.onAuthenticationSuccess(request, response, authentication);
    }
}
