package project.plantly.authTest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.util.UriComponentsBuilder;
import project.plantly.DatabaseCleanup;
import project.plantly.domain.audit.AuditAction;
import project.plantly.domain.audit.AuditActorType;
import project.plantly.domain.audit.AuditLog;
import project.plantly.domain.audit.AuditLogRepository;
import project.plantly.domain.audit.AuditRecorder;
import project.plantly.domain.audit.AuditResult;
import project.plantly.domain.audit.AuditRetentionClass;
import project.plantly.domain.audit.AuditTarget;
import project.plantly.domain.audit.AuditTargetType;
import project.plantly.domain.auth.social.SocialAccount;
import project.plantly.domain.auth.social.SocialProvider;
import project.plantly.domain.auth.social.rejoin.RejoinRestriction;
import project.plantly.domain.auth.social.repository.SocialAccountRepository;
import project.plantly.domain.user.User;
import project.plantly.domain.user.enums.UserRole;
import project.plantly.domain.user.enums.UserStatus;
import project.plantly.domain.user.repository.UserRepository;
import project.plantly.global.security.oauth2.PendingSocialSignupStore;
import project.plantly.global.security.oauth2.SocialTokenRevoker;
import project.plantly.global.security.oauth2.WithdrawalAuthorization;
import project.plantly.global.security.oauth2.WithdrawalReauthStore;
import project.plantly.global.security.oauth2.WithdrawalReauthStore.WithdrawalReauth;

import com.jayway.jsonpath.JsonPath;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 회원 탈퇴 전체 흐름: 네이버 로그인 → 탈퇴 시작 API(의도·난수 저장) → 탈퇴 전용 재인가 → 콜백에서 탈퇴·연동 해제·세션 정리.
// 같은 세션의 일반 소셜 로그인 콜백이 탈퇴를 완료하지 못하는지도 본다(WithdrawalAuthorization).
// 제공자와 통신하는 세 호출(토큰 교환, 사용자 정보, 연동 해제)만 가짜로 바꾸고 나머지는 실제 보안 설정 그대로 돈다.
// 다른 소셜 흐름 테스트와 같은 MockitoBean 구성이라 스프링 컨텍스트를 공유한다.
// 소유 회사 삭제(검색 도큐먼트 갱신이 Postgres 전용)는 WithdrawalServiceTest 가 실제 Postgres 로 본다 — 여기 회원은 회사가 없다.
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
class WithdrawalFlowTest {

    private static final String FRONT = "http://localhost:3000";
    private static final String NAVER_ID = "naver-member";
    private static final String EMAIL = "member@naver.com";

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private SocialAccountRepository socialAccountRepository;
    @Autowired private RejoinRestriction rejoinRestriction;
    @Autowired private DatabaseCleanup databaseCleanup;
    @Autowired private AuditLogRepository auditLogRepository;

    @MockitoBean
    private OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> tokenResponseClient;
    @MockitoBean
    private DefaultOAuth2UserService userInfoClient;
    @MockitoBean
    private SocialTokenRevoker tokenRevoker;
    // 감사 기록기 스파이 — 탈퇴 실패 롤백 테스트만 스텁을 건다(다른 소셜 흐름 테스트도 같은 구성이라 컨텍스트를 공유한다).
    @MockitoSpyBean
    private AuditRecorder auditRecorder;

    private User member;

    @BeforeEach
    void setUp() {
        given(tokenResponseClient.getTokenResponse(any())).willReturn(OAuth2AccessTokenResponse
                .withToken("naver-access-token")
                .tokenType(OAuth2AccessToken.TokenType.BEARER)
                .expiresIn(3600)
                .build());
        given(userInfoClient.loadUser(any())).willReturn(naverUser(NAVER_ID, EMAIL));
        given(tokenRevoker.revoke(any(), any())).willReturn(true);

        member = userRepository.save(User.create(EMAIL, "encoded", "홍길동", null));
        socialAccountRepository.save(SocialAccount.link(member.getId(), SocialProvider.NAVER, NAVER_ID, EMAIL));
    }

    @AfterEach
    void cleanUp() {
        databaseCleanup.execute();
    }

    // ===== 확인 화면·시작 API =====

    @Test
    @DisplayName("미리보기: 함께 지워질 개수와 본인 확인 제공자를 준다")
    void preview() throws Exception {
        MockHttpSession session = login();

        mockMvc.perform(get("/api/v1/users/me/withdrawal").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ownedCompanyCount").value(0))
                .andExpect(jsonPath("$.data.draftCount").value(0))
                .andExpect(jsonPath("$.data.provider").value("NAVER"));
    }

    @Test
    @DisplayName("시작: 재인가 주소를 돌려주고 세션에 탈퇴 의도를 둔다 — 아직 아무것도 지우지 않는다")
    void start() throws Exception {
        MockHttpSession session = login();

        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));

        WithdrawalReauth intent = (WithdrawalReauth) session.getAttribute(WithdrawalReauthStore.SESSION_ATTRIBUTE);
        assertThat(reauthUrl).isEqualTo("/oauth2/authorization/naver?withdrawal=" + intent.nonce());
        assertThat(intent.nonce()).hasSizeGreaterThanOrEqualTo(43);

        // 난수는 우리 서버 안에서만 쓴다 — 제공자로 가는 주소에는 실리지 않는다.
        String providerUrl = mockMvc.perform(get(reauthUrl).session(session)).andReturn().getResponse().getRedirectedUrl();
        assertThat(providerUrl).doesNotContain(intent.nonce()).doesNotContain("withdrawal");
        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
    }

    @Test
    @DisplayName("네이버 재인증: 탈퇴 인가 요청에만 auth_type=reauthenticate 를 붙이고 일반 로그인 요청에는 붙이지 않는다")
    void naverReauthenticateOnlyForWithdrawal() throws Exception {
        MockHttpSession session = login();
        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));

        String withdrawalProviderUrl = mockMvc.perform(get(reauthUrl).session(session))
                .andReturn().getResponse().getRedirectedUrl();
        String loginProviderUrl = mockMvc.perform(get("/oauth2/authorization/naver"))
                .andReturn().getResponse().getRedirectedUrl();

        assertThat(queryParam(withdrawalProviderUrl, "auth_type")).isEqualTo("reauthenticate");
        assertThat(queryParam(withdrawalProviderUrl, "prompt")).isNull();
        assertThat(queryParam(loginProviderUrl, "auth_type")).isNull();
    }

    @Test
    @DisplayName("구글 최소 조치: 탈퇴 인가 요청에만 prompt=select_account 를 붙이고 일반 로그인 요청에는 붙이지 않는다")
    void googleSelectAccountOnlyForWithdrawal() throws Exception {
        // 파라미터는 Resolver 가 withdrawal 표시만 보고 붙인다 — 의도가 맞는지는 콜백에서 따로 본다(forgedNonce 등).
        String withdrawalProviderUrl = mockMvc.perform(get("/oauth2/authorization/google")
                        .param(WithdrawalAuthorization.PARAM, "nonce-1"))
                .andReturn().getResponse().getRedirectedUrl();
        String loginProviderUrl = mockMvc.perform(get("/oauth2/authorization/google"))
                .andReturn().getResponse().getRedirectedUrl();

        assertThat(queryParam(withdrawalProviderUrl, "prompt")).isEqualTo("select_account");
        assertThat(queryParam(withdrawalProviderUrl, "auth_type")).isNull();
        assertThat(queryParam(loginProviderUrl, "prompt")).isNull();
    }

    @Test
    @DisplayName("시작: 관리자는 403 ADMIN_WITHDRAWAL_NOT_ALLOWED, 의도를 두지 않는다")
    void adminCannotStart() throws Exception {
        User admin = userRepository.save(User.builder()
                .email("admin@naver.com").password("encoded").name("관리자").userRole(UserRole.ADMIN).build());
        socialAccountRepository.save(SocialAccount.link(admin.getId(), SocialProvider.NAVER, "naver-admin", "admin@naver.com"));
        given(userInfoClient.loadUser(any())).willReturn(naverUser("naver-admin", "admin@naver.com"));
        MockHttpSession session = login();

        startWithdrawal(session)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ADMIN_WITHDRAWAL_NOT_ALLOWED"));
        assertThat(session.getAttribute(WithdrawalReauthStore.SESSION_ATTRIBUTE)).isNull();
    }

    @Test
    @DisplayName("미리보기·시작 모두 로그인이 필요하다(401)")
    void requiresLogin() throws Exception {
        mockMvc.perform(get("/api/v1/users/me/withdrawal")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/users/me/withdrawal").with(csrf())).andExpect(status().isUnauthorized());
    }

    // ===== 재인가 콜백 =====

    @Test
    @DisplayName("같은 회원으로 확인하면 탈퇴 → 방금 받은 토큰으로 연동 해제 → 세션 종료 → /withdrawn")
    void withdrawSucceeds() throws Exception {
        MockHttpSession session = login();
        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));

        reauthenticate(session, reauthUrl)
                .andExpect(redirectedUrl(FRONT + "/withdrawn"))
                .andExpect(cookie().maxAge("JSESSIONID", 0));

        User user = userRepository.findById(member.getId()).orElseThrow();
        assertThat(user.getUserStatus()).isEqualTo(UserStatus.WITHDRAWN);
        assertThat(socialAccountRepository.findByUserId(member.getId())).isEmpty();
        assertThat(rejoinRestriction.isRestricted(SocialProvider.NAVER, NAVER_ID)).isTrue();

        verify(tokenRevoker).revoke(eq(SocialProvider.NAVER),
                org.mockito.ArgumentMatchers.<OAuth2AuthorizedClient>argThat(client ->
                        client.getAccessToken().getTokenValue().equals("naver-access-token")
                                && client.getClientRegistration().getRegistrationId().equals("naver")));

        // 세션은 끝났다: 무효화되고 세션 쿠키도 만료시킨다(로그아웃 API 와 같은 정리).
        assertThat(session.isInvalid()).isTrue();

        // 감사: 로그인 → 탈퇴 성공(탈퇴 트랜잭션 안에서 기록, 콜백 요청의 IP).
        List<AuditLog> rows = auditRows();
        assertThat(rows).extracting(AuditLog::getAction).containsExactly(AuditAction.LOGIN, AuditAction.WITHDRAWAL);
        assertRow(rows.get(1), AuditAction.WITHDRAWAL, null, AuditActorType.USER, member.getId(), member.getId());
        assertThat(rows.get(1).getIp()).isEqualTo("127.0.0.1");
    }

    @Test
    @DisplayName("연동 해제가 실패해도 탈퇴는 유지되고, 완료 화면에 직접 해제 안내를 띄우도록 unlinkFailed 를 넘긴다")
    void revokeFailureKeepsWithdrawal() throws Exception {
        given(tokenRevoker.revoke(any(), any())).willReturn(false);
        MockHttpSession session = login();
        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));

        reauthenticate(session, reauthUrl)
                .andExpect(redirectedUrl(FRONT + "/withdrawn?unlinkFailed=NAVER"))
                .andExpect(cookie().maxAge("JSESSIONID", 0));

        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.WITHDRAWN);
    }

    @Test
    @DisplayName("다른 회원의 소셜 계정으로 확인하면 아무도 탈퇴하지 않고 로그아웃 → /login?error=WITHDRAWAL_REAUTH_MISMATCH")
    void otherMemberMismatch() throws Exception {
        User other = userRepository.save(User.create("other@naver.com", "encoded", "김철수", null));
        socialAccountRepository.save(SocialAccount.link(other.getId(), SocialProvider.NAVER, "naver-other", "other@naver.com"));
        MockHttpSession session = login();
        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));

        given(userInfoClient.loadUser(any())).willReturn(naverUser("naver-other", "other@naver.com"));
        reauthenticate(session, reauthUrl).andExpect(redirectedUrl(FRONT + "/login?error=WITHDRAWAL_REAUTH_MISMATCH"));

        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(userRepository.findById(other.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        verify(tokenRevoker, never()).revoke(any(), any());
        // 세션이 다른 회원으로 바뀌었던 상태를 남기지 않는다.
        assertThat(session.isInvalid()).isTrue();

        // 감사: 행위자는 확인된 다른 회원, 대상은 탈퇴를 시작한 회원. LOGIN 으로 남기지 않는다.
        List<AuditLog> rows = auditRows();
        assertThat(rows).hasSize(2);
        assertRow(rows.get(1), AuditAction.WITHDRAWAL_REAUTH_FAILED, "WITHDRAWAL_REAUTH_MISMATCH",
                AuditActorType.USER, other.getId(), member.getId());
    }

    @Test
    @DisplayName("가입 안 된 소셜 계정으로 확인하면 탈퇴하지 않고, 가입 대기도 만들지 않고, 로그인된 채 탈퇴 화면으로")
    void unlinkedAccountMismatch() throws Exception {
        MockHttpSession session = login();
        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));

        given(userInfoClient.loadUser(any())).willReturn(naverUser("naver-stranger", "stranger@naver.com"));
        reauthenticate(session, reauthUrl).andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_REAUTH_MISMATCH"));

        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(session.getAttribute(PendingSocialSignupStore.SESSION_ATTRIBUTE)).isNull();
        mockMvc.perform(get("/api/v1/users/me").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value(EMAIL));

        // 감사: 실패 콜백이라 확인된 행위자가 없다(스레드의 SecurityContext 는 비워졌다) → 익명, 대상은 탈퇴를 시작한 회원.
        List<AuditLog> rows = auditRows();
        assertThat(rows).hasSize(2);
        assertRow(rows.get(1), AuditAction.WITHDRAWAL_REAUTH_FAILED, "WITHDRAWAL_REAUTH_MISMATCH",
                AuditActorType.ANONYMOUS, null, member.getId());
    }

    @Test
    @DisplayName("제공자 화면에서 취소하면 로그인된 채 탈퇴 화면으로 — 의도는 1회용이라 다음 콜백은 보통 로그인이다")
    void cancelled() throws Exception {
        MockHttpSession session = login();
        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));

        String state = startAuthorization(session, reauthUrl);
        mockMvc.perform(get("/login/oauth2/code/naver")
                        .param("error", "access_denied")
                        .param("state", state)
                        .session(session))
                .andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_REAUTH_FAILED"));

        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        mockMvc.perform(get("/api/v1/users/me").session(session)).andExpect(status().isOk());

        // 의도는 1회용이라 지워졌다 — 같은 탈퇴 주소로 다시 와도 탈퇴하지 않고, 일반 로그인은 그대로 로그인이다.
        assertThat(session.getAttribute(WithdrawalReauthStore.SESSION_ATTRIBUTE)).isNull();
        reauthenticate(session, reauthUrl)
                .andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_SESSION_EXPIRED"));
        reauthenticate(session, "/oauth2/authorization/naver").andExpect(redirectedUrl(FRONT + "/"));
        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);

        // 감사: 재인가 중 취소도 WITHDRAWAL_REAUTH_FAILED(로그인 취소 제외 규칙은 로그인에만). 다시 온 탈퇴 주소는 의도가 없어
        // 대상 없음, 행위자는 확인된 회원. 마지막 일반 로그인은 LOGIN.
        List<AuditLog> rows = auditRows();
        assertThat(rows).extracting(AuditLog::getAction).containsExactly(AuditAction.LOGIN,
                AuditAction.WITHDRAWAL_REAUTH_FAILED, AuditAction.WITHDRAWAL_REAUTH_FAILED, AuditAction.LOGIN);
        assertRow(rows.get(1), AuditAction.WITHDRAWAL_REAUTH_FAILED, "WITHDRAWAL_REAUTH_FAILED",
                AuditActorType.ANONYMOUS, null, member.getId());
        assertRow(rows.get(2), AuditAction.WITHDRAWAL_REAUTH_FAILED, "WITHDRAWAL_SESSION_EXPIRED",
                AuditActorType.USER, member.getId(), null);
    }

    @Test
    @DisplayName("탈퇴 의도가 만료됐으면 탈퇴하지 않고 WITHDRAWAL_SESSION_EXPIRED")
    void expiredIntent() throws Exception {
        MockHttpSession session = login();
        session.setAttribute(WithdrawalReauthStore.SESSION_ATTRIBUTE,
                new WithdrawalReauth(member.getId(), SocialProvider.NAVER, Instant.now().minusSeconds(1), "nonce-1"));
        String reauthUrl = "/oauth2/authorization/naver?withdrawal=nonce-1";

        reauthenticate(session, reauthUrl).andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_SESSION_EXPIRED"));

        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        verify(tokenRevoker, never()).revoke(any(), any());
        List<AuditLog> rows = auditRows();
        assertThat(rows).hasSize(2);
        assertRow(rows.get(1), AuditAction.WITHDRAWAL_REAUTH_FAILED, "WITHDRAWAL_SESSION_EXPIRED",
                AuditActorType.USER, member.getId(), member.getId());
    }

    @Test
    @DisplayName("의도와 다른 제공자로 확인하면(같은 회원) 탈퇴하지 않고 WITHDRAWAL_REAUTH_MISMATCH — 로그인은 유지된다")
    void otherProviderMismatch() throws Exception {
        MockHttpSession session = login();
        session.setAttribute(WithdrawalReauthStore.SESSION_ATTRIBUTE,
                new WithdrawalReauth(member.getId(), SocialProvider.GOOGLE, Instant.now().plusSeconds(600), "nonce-1"));
        String reauthUrl = "/oauth2/authorization/naver?withdrawal=nonce-1";

        reauthenticate(session, reauthUrl).andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_REAUTH_MISMATCH"));

        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        mockMvc.perform(get("/api/v1/users/me").session(session)).andExpect(status().isOk());
        List<AuditLog> rows = auditRows();
        assertThat(rows).hasSize(2);
        assertRow(rows.get(1), AuditAction.WITHDRAWAL_REAUTH_FAILED, "WITHDRAWAL_REAUTH_MISMATCH",
                AuditActorType.USER, member.getId(), member.getId());
    }

    @Test
    @DisplayName("탈퇴 처리 중 예외: 성공 감사 행을 INSERT 한 뒤라도 탈퇴와 함께 롤백되고, 핸들러가 롤백 뒤 WITHDRAWAL FAILURE 만 독립 기록한다")
    void withdrawalFailure_successRowRolledBack_failureRowRecordedIndependently() throws Exception {
        // record(WITHDRAWAL) 가 실제로 성공 행을 INSERT 한 뒤 예외를 던지게 한다. 그 시점은 탈퇴 트랜잭션 안이고 행이 보인다.
        // (IP 를 46자로 넣는 방식은 실패 기록까지 막아 이 검증에 쓸 수 없다)
        AtomicBoolean insideTransaction = new AtomicBoolean();
        AtomicLong successRowsBeforeThrow = new AtomicLong();
        doAnswer(invocation -> {
            invocation.callRealMethod();
            insideTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            successRowsBeforeThrow.set(auditRows().stream()
                    .filter(row -> row.getAction() == AuditAction.WITHDRAWAL && row.getResult() == AuditResult.SUCCESS)
                    .count());
            throw new IllegalStateException("탈퇴 처리 중 예기치 않은 오류(테스트)");
        }).when(spyBehindProxy()).record(eq(AuditAction.WITHDRAWAL), any(AuditTarget.class));

        MockHttpSession session = login();
        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));
        reauthenticate(session, reauthUrl)
                .andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_REAUTH_FAILED"));

        // 예외 직전: 탈퇴 트랜잭션 안에서 성공 행이 실제로 들어가 있었다.
        assertThat(insideTransaction).isTrue();
        assertThat(successRowsBeforeThrow).hasValue(1);
        // 탈퇴 전체가 롤백됐다.
        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(socialAccountRepository.findByUserId(member.getId())).hasSize(1);
        verify(tokenRevoker, never()).revoke(any(), any());
        // 감사: 성공 행은 없고, 롤백 뒤 트랜잭션 밖에서 독립 기록한 실패 행만 남았다.
        List<AuditLog> rows = auditRows();
        assertThat(rows).extracting(AuditLog::getAction).containsExactly(AuditAction.LOGIN, AuditAction.WITHDRAWAL);
        assertRow(rows.get(1), AuditAction.WITHDRAWAL, "INTERNAL_ERROR", AuditActorType.USER, member.getId(), member.getId());
    }

    // ===== 탈퇴 의도는 탈퇴 전용 인가 요청에만 묶인다 =====

    @Test
    @DisplayName("탈퇴를 시작해 둔 세션이라도 일반 소셜 로그인 콜백은 로그인일 뿐 탈퇴하지 않는다 — 의도도 그대로 남는다")
    void plainLoginDoesNotWithdraw() throws Exception {
        MockHttpSession session = login();
        String reauthUrl = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));

        // 탭을 닫아 콜백이 안 온 뒤, 다른 탭이나 외부 링크로 일반 로그인이 일어난 경우.
        reauthenticate(session, "/oauth2/authorization/naver").andExpect(redirectedUrl(FRONT + "/"));

        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        verify(tokenRevoker, never()).revoke(any(), any());
        assertThat(session.getAttribute(WithdrawalReauthStore.SESSION_ATTRIBUTE)).isNotNull();

        // 탈퇴 전용 주소로 확인하면 그때는 탈퇴된다.
        reauthenticate(session, reauthUrl).andExpect(redirectedUrl(FRONT + "/withdrawn"));
        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.WITHDRAWN);
        // 감사: 일반 로그인 콜백은 LOGIN, 탈퇴 콜백은 LOGIN 없이 WITHDRAWAL.
        assertThat(auditRows()).extracting(AuditLog::getAction)
                .containsExactly(AuditAction.LOGIN, AuditAction.LOGIN, AuditAction.WITHDRAWAL);
    }

    @Test
    @DisplayName("일반 로그인의 실패 콜백(제공자 화면 취소)도 탈퇴 의도를 건드리지 않고 로그인 실패로 처리한다")
    void plainLoginFailureLeavesIntent() throws Exception {
        MockHttpSession session = login();
        startWithdrawal(session).andExpect(status().isOk());

        String state = startAuthorization(session, "/oauth2/authorization/naver");
        mockMvc.perform(get("/login/oauth2/code/naver")
                        .param("error", "access_denied")
                        .param("state", state)
                        .session(session))
                .andExpect(redirectedUrl(FRONT + "/login?error=SOCIAL_LOGIN_FAILED"));

        assertThat(session.getAttribute(WithdrawalReauthStore.SESSION_ATTRIBUTE)).isNotNull();
        // 감사: 일반 로그인의 취소라 거절 행도, 탈퇴 실패 행도 없다.
        assertThat(auditRows()).extracting(AuditLog::getAction).containsExactly(AuditAction.LOGIN);
    }

    @Test
    @DisplayName("난수가 틀린 탈퇴 주소(만들어 낸 링크)는 탈퇴하지 않고 만료로 안내한다 — 진짜 의도는 남는다")
    void forgedNonce() throws Exception {
        MockHttpSession session = login();
        startWithdrawal(session).andExpect(status().isOk());

        reauthenticate(session, "/oauth2/authorization/naver?withdrawal=forged")
                .andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_SESSION_EXPIRED"));

        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
        verify(tokenRevoker, never()).revoke(any(), any());
        assertThat(session.getAttribute(WithdrawalReauthStore.SESSION_ATTRIBUTE)).isNotNull();
        // 감사: 난수가 안 맞으면 의도를 꺼내지 않으므로 대상 없음.
        List<AuditLog> rows = auditRows();
        assertThat(rows).hasSize(2);
        assertRow(rows.get(1), AuditAction.WITHDRAWAL_REAUTH_FAILED, "WITHDRAWAL_SESSION_EXPIRED",
                AuditActorType.USER, member.getId(), null);
    }

    @Test
    @DisplayName("탈퇴를 다시 시작하면 이전 주소는 더 쓸 수 없다")
    void restartReplacesNonce() throws Exception {
        MockHttpSession session = login();
        String first = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));
        String second = reauthUrl(startWithdrawal(session).andExpect(status().isOk()));
        assertThat(second).isNotEqualTo(first);

        reauthenticate(session, first)
                .andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_SESSION_EXPIRED"));
        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);

        reauthenticate(session, second).andExpect(redirectedUrl(FRONT + "/withdrawn"));
    }

    @Test
    @DisplayName("탈퇴를 시작하지 않은 세션에 탈퇴 주소로 와도 탈퇴하지 않는다")
    void nonceWithoutIntent() throws Exception {
        MockHttpSession session = login();

        reauthenticate(session, "/oauth2/authorization/naver?withdrawal=anything")
                .andExpect(redirectedUrl(FRONT + "/account/withdraw?error=WITHDRAWAL_SESSION_EXPIRED"));
        assertThat(userRepository.findById(member.getId()).orElseThrow().getUserStatus()).isEqualTo(UserStatus.ACTIVE);
    }

    // ---- 헬퍼 ----

    // 스파이는 트랜잭션 프록시 안쪽(대상 객체)에 있다. 프록시로 스텁을 걸면 MANDATORY 검사가 먼저 돌아 실패하므로
    // 대상에 직접 건다. 실제 호출은 여전히 프록시(MANDATORY)를 지나 스파이에 닿는다.
    private AuditRecorder spyBehindProxy() {
        return AopTestUtils.getUltimateTargetObject(auditRecorder);
    }

    private List<AuditLog> auditRows() {
        return auditLogRepository.findAll().stream()
                .sorted((a, b) -> Long.compare(a.getId(), b.getId()))
                .toList();
    }

    // errorCode 가 null 이면 SUCCESS 행. targetUserId 가 null 이면 대상 없음.
    private static void assertRow(AuditLog row, AuditAction action, String errorCode, AuditActorType actorType,
                                  Long actorUserId, Long targetUserId) {
        assertThat(row.getAction()).isEqualTo(action);
        assertThat(row.getResult()).isEqualTo(errorCode == null ? AuditResult.SUCCESS : AuditResult.FAILURE);
        assertThat(row.getErrorCode()).isEqualTo(errorCode);
        assertThat(row.getActorType()).isEqualTo(actorType);
        assertThat(row.getActorUserId()).isEqualTo(actorUserId);
        assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.MEMBER);
        assertThat(row.getTargetType()).isEqualTo(targetUserId == null ? null : AuditTargetType.USER);
        assertThat(row.getTargetId()).isEqualTo(targetUserId);
        assertThat(row.getDetail()).isNull();
    }

    // 네이버 로그인(인가 시작 → 콜백)으로 세션을 만든다.
    private MockHttpSession login() throws Exception {
        MvcResult start = mockMvc.perform(get("/oauth2/authorization/naver")).andReturn();
        MockHttpSession session = (MockHttpSession) start.getRequest().getSession(false);
        callback(session, state(start)).andExpect(redirectedUrl(FRONT + "/"));
        assertThat(session.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)).isNotNull();
        return session;
    }

    private ResultActions startWithdrawal(MockHttpSession session) throws Exception {
        return mockMvc.perform(post("/api/v1/users/me/withdrawal").session(session).with(csrf()));
    }

    private static String reauthUrl(ResultActions startResult) throws Exception {
        String body = startResult.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.data.reauthUrl");
    }

    // 로그인된 세션 그대로 주어진 인가 시작 주소로 다시 인가를 받는다
    // (탈퇴 본인 확인이면 시작 API 의 reauthUrl, 일반 로그인이면 /oauth2/authorization/naver).
    private ResultActions reauthenticate(MockHttpSession session, String authorizationUrl) throws Exception {
        return callback(session, startAuthorization(session, authorizationUrl));
    }

    private String startAuthorization(MockHttpSession session, String authorizationUrl) throws Exception {
        return state(mockMvc.perform(get(authorizationUrl).session(session))
                .andExpect(status().is3xxRedirection())
                .andReturn());
    }

    private ResultActions callback(MockHttpSession session, String state) throws Exception {
        return mockMvc.perform(get("/login/oauth2/code/naver")
                .param("code", "test-code")
                .param("state", state)
                .session(session));
    }

    private static String state(MvcResult authorizationStart) {
        return queryParam(authorizationStart.getResponse().getRedirectedUrl(), "state");
    }

    private static String queryParam(String url, String name) {
        String value = UriComponentsBuilder.fromUriString(url).build().getQueryParams().getFirst(name);
        return value == null ? null : URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static DefaultOAuth2User naverUser(String id, String email) {
        Map<String, Object> attributes = Map.of(
                "resultcode", "00",
                "message", "success",
                "response", Map.of("id", id, "email", email, "name", "홍길동"));
        return new DefaultOAuth2User(Set.of(), attributes, "response");
    }
}
