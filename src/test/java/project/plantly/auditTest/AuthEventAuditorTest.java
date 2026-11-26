package project.plantly.auditTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.test.util.ReflectionTestUtils;
import project.plantly.domain.audit.AuditAction;
import project.plantly.domain.audit.AuditActor;
import project.plantly.domain.audit.AuditActorType;
import project.plantly.domain.audit.AuditDetail;
import project.plantly.domain.audit.AuditEntry;
import project.plantly.domain.audit.AuditRecorder;
import project.plantly.domain.audit.AuditResult;
import project.plantly.domain.audit.AuditTarget;
import project.plantly.domain.audit.AuthEventAuditor;
import project.plantly.domain.auth.social.SocialProvider;
import project.plantly.domain.user.User;
import project.plantly.domain.user.enums.UserRole;
import project.plantly.global.exception.CommonErrorCode;
import project.plantly.global.security.UserPrincipal;
import project.plantly.global.security.oauth2.SocialLoginErrorCode;
import project.plantly.global.security.oauth2.WithdrawalReauthErrorCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

// 계정 이벤트 기록의 판정 규칙(거절 표·제공자 detail·로그아웃)과 fail-open 경계. 스프링 없이 본다.
@ExtendWith(OutputCaptureExtension.class)
class AuthEventAuditorTest {

    private static final String IP = "203.0.113.9";

    private final AuditRecorder recorder = mock(AuditRecorder.class);
    private final AuthEventAuditor auditor = new AuthEventAuditor(recorder);

    @Test
    @DisplayName("로그인 거절 표: 정지·이메일 충돌·재가입 제한·그 밖의 실패는 LOGIN_REJECTED + 상수명, 익명·대상 없음·제공자")
    void loginRejected_recordedCodes() {
        for (SocialLoginErrorCode code : new SocialLoginErrorCode[]{SocialLoginErrorCode.ACCOUNT_SUSPENDED,
                SocialLoginErrorCode.EMAIL_IN_USE, SocialLoginErrorCode.REJOIN_RESTRICTED}) {
            AuditEntry entry = rejectAndCapture(code.exception("판정"));
            assertThat(entry.errorCode()).isEqualTo(code.name());
        }
        // 프레임워크·제공자 오류(우리 코드가 아님) → SOCIAL_LOGIN_FAILED
        AuditEntry entry = rejectAndCapture(new OAuth2AuthenticationException(new OAuth2Error("invalid_token_response")));

        assertThat(entry.action()).isEqualTo(AuditAction.LOGIN_REJECTED);
        assertThat(entry.result()).isEqualTo(AuditResult.FAILURE);
        assertThat(entry.errorCode()).isEqualTo("SOCIAL_LOGIN_FAILED");
        assertThat(entry.actor()).isEqualTo(AuditActor.anonymous());
        assertThat(entry.target()).isEqualTo(AuditTarget.none());
        assertThat(entry.detail()).isEqualTo(AuditDetail.provider(SocialProvider.NAVER));
        assertThat(entry.ip()).isEqualTo(IP);
    }

    @Test
    @DisplayName("가입 필요·사용자 취소(access_denied)는 남기지 않는다")
    void loginRejected_notRecorded() {
        auditor.loginRejected(callback("naver"), SocialLoginErrorCode.SIGNUP_REQUIRED.exception("가입 필요"));
        auditor.loginRejected(callback("naver"), new OAuth2AuthenticationException(new OAuth2Error("access_denied")));

        verify(recorder, never()).recordIndependently(any());
    }

    @Test
    @DisplayName("제공자 detail 은 콜백 경로가 아는 제공자일 때만 — 모르는 조각·다른 경로면 detail 없음")
    void providerDetail() {
        assertThat(rejectAndCapture(callback("google"), new BadCredentialsException("x")).detail())
                .isEqualTo(AuditDetail.provider(SocialProvider.GOOGLE));
        assertThat(rejectAndCapture(callback("kakao"), new BadCredentialsException("x")).detail()).isNull();
        assertThat(rejectAndCapture(new MockHttpServletRequest("GET", "/api/v1/other"), new BadCredentialsException("x"))
                .detail()).isNull();
    }

    @Test
    @DisplayName("로그인: 관리자면 ADMIN 행위자 / 로그아웃: 로그인돼 있던 경우만, 인증이 없으면 남기지 않는다")
    void loginAndLogout() {
        auditor.login(callback("naver"), tokenOf(7L, UserRole.ADMIN));
        AuditEntry login = captureOne();
        assertThat(login.action()).isEqualTo(AuditAction.LOGIN);
        assertThat(login.result()).isEqualTo(AuditResult.SUCCESS);
        assertThat(login.actor()).isEqualTo(new AuditActor(AuditActorType.ADMIN, 7L));
        assertThat(login.target()).isEqualTo(AuditTarget.none());

        AuditRecorder logoutRecorder = mock(AuditRecorder.class);
        AuthEventAuditor logoutAuditor = new AuthEventAuditor(logoutRecorder);
        logoutAuditor.logout(callback("naver"), null);
        verify(logoutRecorder, never()).recordIndependently(any());
        logoutAuditor.logout(callback("naver"), tokenOf(9L, UserRole.MEMBER));
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(logoutRecorder).recordIndependently(captor.capture());
        assertThat(captor.getValue().action()).isEqualTo(AuditAction.LOGOUT);
        assertThat(captor.getValue().actor()).isEqualTo(new AuditActor(AuditActorType.USER, 9L));
    }

    @Test
    @DisplayName("탈퇴 실패·본인 확인 실패: 코드는 넘긴 상수명, 대상은 탈퇴를 시작한 회원(없으면 대상 없음), 인증이 없으면 익명")
    void withdrawalEvents() {
        auditor.withdrawalFailed(callback("naver"), tokenOf(9L, UserRole.MEMBER), 9L, CommonErrorCode.INTERNAL_ERROR);
        AuditEntry failed = captureOne();
        assertThat(failed.action()).isEqualTo(AuditAction.WITHDRAWAL);
        assertThat(failed.result()).isEqualTo(AuditResult.FAILURE);
        assertThat(failed.errorCode()).isEqualTo("INTERNAL_ERROR");
        assertThat(failed.target()).isEqualTo(AuditTarget.user(9L));

        AuditRecorder reauthRecorder = mock(AuditRecorder.class);
        new AuthEventAuditor(reauthRecorder).withdrawalReauthFailed(callback("naver"), null, 9L,
                WithdrawalReauthErrorCode.WITHDRAWAL_REAUTH_FAILED);
        new AuthEventAuditor(reauthRecorder).withdrawalReauthFailed(callback("naver"), tokenOf(9L, UserRole.MEMBER),
                null, WithdrawalReauthErrorCode.WITHDRAWAL_SESSION_EXPIRED);
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(reauthRecorder, times(2)).recordIndependently(captor.capture());
        assertThat(captor.getAllValues()).extracting(AuditEntry::actor, AuditEntry::target, AuditEntry::errorCode)
                .containsExactly(
                        tuple(AuditActor.anonymous(), AuditTarget.user(9L),
                                "WITHDRAWAL_REAUTH_FAILED"),
                        tuple(new AuditActor(AuditActorType.USER, 9L), AuditTarget.none(),
                                "WITHDRAWAL_SESSION_EXPIRED"));
    }

    @Test
    @DisplayName("조립이 실패하면(IP 길이 초과) 예외 없이 끝나고 기록하지 않는다 — 로그에 요청 값 없음")
    void assemblyFailureIsSwallowed(CapturedOutput output) {
        String tooLongIp = "8".repeat(AuditEntry.IP_MAX_LENGTH + 1);
        MockHttpServletRequest request = callback("naver");
        request.setRemoteAddr(tooLongIp);

        assertThatCode(() -> {
            auditor.login(request, tokenOf(9L, UserRole.MEMBER));
            auditor.loginRejected(request, SocialLoginErrorCode.ACCOUNT_SUSPENDED.exception("정지"));
            auditor.logout(request, tokenOf(9L, UserRole.MEMBER));
            auditor.withdrawalFailed(request, tokenOf(9L, UserRole.MEMBER), 9L, CommonErrorCode.INTERNAL_ERROR);
            auditor.withdrawalReauthFailed(request, null, 9L, WithdrawalReauthErrorCode.WITHDRAWAL_REAUTH_FAILED);
        }).doesNotThrowAnyException();

        verify(recorder, never()).recordIndependently(any());
        assertThat(output.getOut())
                .contains("감사 기록 조립 실패: action=LOGIN, exception=IllegalArgumentException")
                .contains("action=LOGIN_REJECTED").contains("action=LOGOUT")
                .contains("action=WITHDRAWAL,").contains("action=WITHDRAWAL_REAUTH_FAILED")
                .doesNotContain(tooLongIp);
    }

    @Test
    @DisplayName("기록 호출이 예외를 던져도 삼킨다 — 경계는 recordIndependently 호출까지 덮는다")
    void recorderFailureIsSwallowed() {
        doThrow(new IllegalStateException("boom")).when(recorder).recordIndependently(any());

        assertThatCode(() -> auditor.login(callback("naver"), tokenOf(9L, UserRole.MEMBER))).doesNotThrowAnyException();
    }

    private AuditEntry rejectAndCapture(Exception exception) {
        return rejectAndCapture(callback("naver"), exception);
    }

    private static AuditEntry rejectAndCapture(MockHttpServletRequest request, Exception exception) {
        AuditRecorder recorder = mock(AuditRecorder.class);
        new AuthEventAuditor(recorder).loginRejected(request,
                (AuthenticationException) exception);
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(recorder).recordIndependently(captor.capture());
        return captor.getValue();
    }

    private AuditEntry captureOne() {
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(recorder).recordIndependently(captor.capture());
        return captor.getValue();
    }

    private static MockHttpServletRequest callback(String registrationId) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/" + registrationId);
        request.setRemoteAddr(IP);
        return request;
    }

    private static Authentication tokenOf(Long id, UserRole role) {
        User user = User.builder().email("x@audit.test").password("p").name("n").userRole(role).build();
        ReflectionTestUtils.setField(user, "id", id);
        UserPrincipal principal = new UserPrincipal(user);
        return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
    }
}
