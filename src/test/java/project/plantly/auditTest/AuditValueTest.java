package project.plantly.auditTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.test.util.ReflectionTestUtils;
import project.plantly.domain.audit.*;
import project.plantly.domain.auth.social.SocialProvider;
import project.plantly.domain.user.User;
import project.plantly.domain.user.enums.UserRole;
import project.plantly.global.security.UserPrincipal;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 감사 로그 값 객체의 규칙: detail 형식·길이 상한, 기록 입력 검증, 분류 규칙, 행위자 판정, 로그 문자열에 개인정보 미포함.
class AuditValueTest {

    @Test
    @DisplayName("detail 은 팩토리 3개의 형식으로만 만들어진다")
    void detailFormats() {
        assertThat(AuditDetail.subjectIds(List.of(12L, 15L, 40L)).value()).isEqualTo("ids=12,15,40");
        assertThat(AuditDetail.subjectIds(List.of()).value()).isEqualTo("ids=");
        assertThat(AuditDetail.deniedRequest("PATCH", "/api/v1/companies/{id}").value())
                .isEqualTo("PATCH /api/v1/companies/{id}");
        assertThat(AuditDetail.provider(SocialProvider.NAVER).value()).isEqualTo("provider=NAVER");
    }

    @Test
    @DisplayName("한 페이지 상한(100명)의 id 가 전부 19자리여도 detail 에 들어간다 — 2,003자")
    void worstCaseSubjectIdsFit() {
        AuditDetail detail = AuditDetail.subjectIds(Collections.nCopies(100, Long.MAX_VALUE));

        assertThat(detail.value()).hasSize(2_003);
        assertThat(detail.value().length()).isLessThanOrEqualTo(AuditDetail.MAX_LENGTH);
    }

    @Test
    @DisplayName("길이 상한을 넘는 detail 은 DB 에 가기 전에 거절된다 — 메시지에 id 를 싣지 않는다")
    void oversizedDetailIsRejected() {
        // 19자리 id 102개 = 2,043자까지 들어가고 103개(2,063자)부터 넘는다.
        assertThat(AuditDetail.subjectIds(Collections.nCopies(102, Long.MAX_VALUE)).value()).hasSize(2_043);
        List<Long> tooMany = Collections.nCopies(103, Long.MAX_VALUE);

        assertThatThrownBy(() -> AuditDetail.subjectIds(tooMany))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max=" + AuditDetail.MAX_LENGTH)
                .hasMessageNotContaining(String.valueOf(Long.MAX_VALUE));
    }

    @Test
    @DisplayName("detail 의 빈 메서드·경로 패턴·null id 는 거절된다")
    void detailRejectsBlankParts() {
        assertThatThrownBy(() -> AuditDetail.deniedRequest(" ", "/api")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditDetail.deniedRequest("GET", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditDetail.subjectIds(java.util.Arrays.asList(1L, null)))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("기록 입력: 성공엔 errorCode 가 없고, 실패엔 반드시 있다")
    void entryResultAndErrorCode() {
        AuditActor actor = AuditActor.anonymous();

        assertThatThrownBy(() -> new AuditEntry(actor, AuditAction.LOGIN, AuditTarget.none(),
                AuditResult.SUCCESS, "SOME_CODE", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditEntry.failure(actor, AuditAction.LOGIN_REJECTED, AuditTarget.none(),
                " ", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(AuditEntry.failure(actor, AuditAction.LOGIN_REJECTED, AuditTarget.none(),
                "ACCOUNT_SUSPENDED", null, null).errorCode()).isEqualTo("ACCOUNT_SUSPENDED");
    }

    @Test
    @DisplayName("기록 입력·detail 의 문자열 표현에 IP 와 정보주체 id 가 없다")
    void toStringHasNoPersonalData() {
        AuditEntry entry = AuditEntry.success(new AuditActor(AuditActorType.ADMIN, 1L), AuditAction.ADMIN_USER_LIST_VIEW,
                AuditTarget.none(), "203.0.113.7", AuditDetail.subjectIds(List.of(777L)));

        assertThat(entry.toString()).doesNotContain("203.0.113.7").doesNotContain("777");
        assertThat(entry.detail().toString()).doesNotContain("777");
    }

    @Test
    @DisplayName("대상은 종류와 id 가 함께 있거나 함께 없다")
    void targetConsistency() {
        assertThat(AuditTarget.company(3L)).isEqualTo(new AuditTarget(AuditTargetType.COMPANY, 3L));
        assertThat(AuditTarget.none().type()).isNull();
        assertThatThrownBy(() -> new AuditTarget(AuditTargetType.USER, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditTarget.company(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("보관 분류: 관리자만 ADMIN, 회원·익명은 MEMBER")
    void retentionClassRule() {
        assertThat(AuditRetentionClass.of(AuditActorType.ADMIN)).isEqualTo(AuditRetentionClass.ADMIN);
        assertThat(AuditRetentionClass.of(AuditActorType.USER)).isEqualTo(AuditRetentionClass.MEMBER);
        assertThat(AuditRetentionClass.of(AuditActorType.ANONYMOUS)).isEqualTo(AuditRetentionClass.MEMBER);
    }

    @Test
    @DisplayName("행에 저장되는 분류는 행위자에서 나온다")
    void logTakesRetentionClassFromActor() {
        AuditLog adminRow = AuditLog.of(AuditEntry.success(new AuditActor(AuditActorType.ADMIN, 1L),
                AuditAction.COMPANY_UPDATE, AuditTarget.company(9L), null, null), LocalDateTime.now());
        AuditLog userRow = AuditLog.of(AuditEntry.success(new AuditActor(AuditActorType.USER, 2L),
                AuditAction.COMPANY_UPDATE, AuditTarget.company(9L), null, null), LocalDateTime.now());

        assertThat(adminRow.getRetentionClass()).isEqualTo(AuditRetentionClass.ADMIN);
        assertThat(userRow.getRetentionClass()).isEqualTo(AuditRetentionClass.MEMBER);
    }

    @Test
    @DisplayName("행위자 판정: 관리자 → ADMIN, 회원 → USER, 인증 없음·익명 토큰 → ANONYMOUS")
    void actorFromAuthentication() {
        assertThat(AuditActor.from(authenticationOf(10L, UserRole.ADMIN)))
                .isEqualTo(new AuditActor(AuditActorType.ADMIN, 10L));
        assertThat(AuditActor.from(authenticationOf(20L, UserRole.MEMBER)))
                .isEqualTo(new AuditActor(AuditActorType.USER, 20L));
        assertThat(AuditActor.from(null)).isEqualTo(AuditActor.anonymous());
        assertThat(AuditActor.from(new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")))).isEqualTo(AuditActor.anonymous());
    }

    @Test
    @DisplayName("익명이 아닌 행위자는 회원 id 가 있어야 하고, 익명은 없어야 한다")
    void actorIdConsistency() {
        assertThatThrownBy(() -> new AuditActor(AuditActorType.USER, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuditActor(AuditActorType.ANONYMOUS, 1L)).isInstanceOf(IllegalArgumentException.class);
    }

    static UsernamePasswordAuthenticationToken authenticationOf(Long userId, UserRole role) {
        User user = User.builder().email("u" + userId + "@test.com").password("x").name("이름").userRole(role).build();
        ReflectionTestUtils.setField(user, "id", userId);
        UserPrincipal principal = new UserPrincipal(user);
        return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
    }
}
