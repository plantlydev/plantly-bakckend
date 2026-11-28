package project.plantly.domain.audit;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.lang.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.stereotype.Component;
import project.plantly.domain.auth.social.SocialProvider;
import project.plantly.global.exception.ErrorCode;
import project.plantly.global.security.oauth2.SocialLoginErrorCode;

import java.util.function.Supplier;

// 계정 이벤트(로그인·로그인 거절·로그아웃·탈퇴 실패·탈퇴 본인 확인 실패)를 독립 기록으로 남긴다. 보안 핸들러들이 부른다(설계안 2절 표).
//
// fail-open 경계(AccessDeniedAuditor 와 같은 이유): 판정 · AuditEntry 조립 · recordIndependently 호출 전체를 하나의 try 에 둔다.
// 조립이 실패하면(행위자 불변식, IP 길이 등) 핸들러가 예외로 끝나 로그인·로그아웃 응답이 깨진다. 기록을 잃고 ERROR 로그만 남긴다.
// 부르는 곳은 전부 트랜잭션 밖(필터 단계 핸들러)이다 — 탈퇴 실패는 탈퇴 트랜잭션이 롤백을 끝낸 뒤의 catch 에서 부른다.
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthEventAuditor {

    // 소셜 로그인 콜백 경로(프레임워크 기본값, SecurityConfig). 마지막 조각이 registrationId 다.
    private static final String CALLBACK_PREFIX = "/login/oauth2/code/";

    private final AuditRecorder auditRecorder;

    // 소셜 로그인 성공. 관리자 로그인은 actor_type 이 ADMIN 이라 ADMIN 분류가 된다.
    public void login(HttpServletRequest request, Authentication authentication) {
        record(AuditAction.LOGIN, () -> AuditEntry.success(
                AuditActor.from(authentication), AuditAction.LOGIN, AuditTarget.none(), request.getRemoteAddr(), null));
    }

    // 소셜 로그인 거절(설계안 2절 "로그인 거절·실패 구분").
    //  - 가입 필요: 정상 흐름이라 안 남긴다(실패 핸들러가 그 분기를 먼저 끝내지만 여기서도 막는다).
    //  - 제공자 화면에서 사용자가 취소(OAuth2 오류 코드 access_denied): 안 남긴다. SocialLoginErrorCode.from 은 취소를
    //    SOCIAL_LOGIN_FAILED 로 접으므로 원래 오류 코드로 본다.
    //  - 그 밖: LOGIN_REJECTED, error_code = SocialLoginErrorCode 상수명, detail = 제공자.
    // 행위자는 익명, 대상은 없다(거절 행의 회원 식별은 하지 않는다 — 설계안 10절).
    public void loginRejected(HttpServletRequest request, AuthenticationException exception) {
        if (isUserCancel(exception)) {
            return;
        }
        record(AuditAction.LOGIN_REJECTED, () -> {
            SocialLoginErrorCode code = SocialLoginErrorCode.from(exception);
            if (code == SocialLoginErrorCode.SIGNUP_REQUIRED) {
                return null;
            }
            return AuditEntry.failure(AuditActor.anonymous(), AuditAction.LOGIN_REJECTED, AuditTarget.none(),
                    code.name(), request.getRemoteAddr(), providerOf(request));
        });
    }

    // 로그아웃. 받은 인증(로그아웃 직전의 것)으로 행위자를 정한다. 로그인하지 않은 로그아웃은 남기지 않는다.
    public void logout(HttpServletRequest request, @Nullable Authentication authentication) {
        record(AuditAction.LOGOUT, () -> {
            AuditActor actor = AuditActor.from(authentication);
            if (actor.type() == AuditActorType.ANONYMOUS) {
                return null;
            }
            return AuditEntry.success(actor, AuditAction.LOGOUT, AuditTarget.none(), request.getRemoteAddr(), null);
        });
    }

    // 본인 확인은 됐는데 탈퇴 처리(WithdrawalService.withdraw)가 실패했다. 탈퇴 트랜잭션은 이미 롤백됐다.
    // errorCode: 거절이면 그 BusinessException 의 코드, 예기치 않은 오류면 CommonErrorCode.INTERNAL_ERROR.
    public void withdrawalFailed(HttpServletRequest request, Authentication authentication, Long userId,
                                 ErrorCode errorCode) {
        record(AuditAction.WITHDRAWAL, () -> AuditEntry.failure(
                AuditActor.from(authentication), AuditAction.WITHDRAWAL, AuditTarget.user(userId),
                errorCode.name(), request.getRemoteAddr(), null));
    }

    // 탈퇴 본인 확인(재인가)이 탈퇴로 끝나지 않았다. code 는 리다이렉트에 실은 상수(WithdrawalReauthErrorCode)다.
    //  - authentication: 성공 콜백이면 방금 확인된 인증(다른 회원으로 확인됐으면 그 회원). 실패 콜백이면 null —
    //    스프링 시큐리티가 실패 처리 전에 스레드의 SecurityContext 를 비우므로 확인된 행위자가 없다 → 익명.
    //  - intentUserId: 탈퇴를 시작한 회원(세션의 탈퇴 의도). 의도가 없거나 난수가 안 맞으면 null → 대상 없음.
    public void withdrawalReauthFailed(HttpServletRequest request, @Nullable Authentication authentication,
                                       @Nullable Long intentUserId, Enum<?> code) {
        record(AuditAction.WITHDRAWAL_REAUTH_FAILED, () -> AuditEntry.failure(
                AuditActor.from(authentication), AuditAction.WITHDRAWAL_REAUTH_FAILED,
                intentUserId == null ? AuditTarget.none() : AuditTarget.user(intentUserId),
                code.name(), request.getRemoteAddr(), null));
    }

    // entry 가 null 이면 남길 것이 없다는 판정이다.
    private void record(AuditAction action, Supplier<AuditEntry> entry) {
        try {
            AuditEntry built = entry.get();
            if (built != null) {
                auditRecorder.recordIndependently(built);
            }
        } catch (RuntimeException e) {
            // 예외 객체·메시지는 넘기지 않는다(AuditRecorder 와 같은 원칙 — 요청 값이 메시지에 섞일 수 있다).
            log.error("감사 기록 조립 실패: action={}, exception={}, rootCause={}",
                    action,
                    e.getClass().getSimpleName(),
                    NestedExceptionUtils.getMostSpecificCause(e).getClass().getSimpleName());
        }
    }

    private static boolean isUserCancel(AuthenticationException exception) {
        return exception instanceof OAuth2AuthenticationException oauth2Exception
                && OAuth2ErrorCodes.ACCESS_DENIED.equals(oauth2Exception.getError().getErrorCode());
    }

    // 콜백 경로의 registrationId 가 아는 제공자일 때만 detail 을 만든다. 요청 값을 그대로 넣지 않는다.
    private static AuditDetail providerOf(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!path.startsWith(CALLBACK_PREFIX)) {
            return null;
        }
        String registrationId = path.substring(CALLBACK_PREFIX.length());
        for (SocialProvider provider : SocialProvider.values()) {
            if (provider.name().equalsIgnoreCase(registrationId)) {
                return AuditDetail.provider(provider);
            }
        }
        return null;
    }
}
