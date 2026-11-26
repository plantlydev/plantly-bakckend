package project.plantly.auditTest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerMapping;
import project.plantly.domain.audit.AccessDeniedAuditor;
import project.plantly.domain.audit.AuditAction;
import project.plantly.domain.audit.AuditEntry;
import project.plantly.domain.audit.AuditRecorder;
import project.plantly.domain.audit.AuditResult;
import project.plantly.domain.audit.AuditTarget;
import project.plantly.domain.company.exception.CompanyErrorCode;
import project.plantly.global.exception.CommonErrorCode;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

// 권한 거절 기록의 조립 규칙(대상·detail)과 fail-open 경계. 스프링 없이 본다.
@ExtendWith(OutputCaptureExtension.class)
class AccessDeniedAuditorTest {

    private final AuditRecorder recorder = mock(AuditRecorder.class);
    private final AccessDeniedAuditor auditor = new AccessDeniedAuditor(recorder);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("관리자 회원 경로의 userId → 회원 대상, 실제 URI 가 아닌 패턴이 detail")
    void userIdTarget() {
        MockHttpServletRequest request = request("GET", "/api/v1/admin/users/{userId}", Map.of("userId", "15"));

        AuditEntry entry = recordAndCapture(request, CommonErrorCode.FORBIDDEN);

        assertThat(entry.action()).isEqualTo(AuditAction.ACCESS_DENIED);
        assertThat(entry.result()).isEqualTo(AuditResult.FAILURE);
        assertThat(entry.errorCode()).isEqualTo("FORBIDDEN");
        assertThat(entry.target()).isEqualTo(AuditTarget.user(15L));
        assertThat(entry.detail().value()).isEqualTo("GET /api/v1/admin/users/{userId}");
        assertThat(entry.ip()).isEqualTo("203.0.113.9");
    }

    @Test
    @DisplayName("회사 경로(사용자·관리자)의 id → 회사 대상")
    void companyIdTarget() {
        assertThat(AccessDeniedAuditorTargets.of("/api/v1/companies/{id}/tags", Map.of("id", "120")))
                .isEqualTo(AuditTarget.company(120L));
        assertThat(AccessDeniedAuditorTargets.of("/api/v1/admin/companies/{id}", Map.of("id", "7")))
                .isEqualTo(AuditTarget.company(7L));
    }

    @Test
    @DisplayName("그 밖의 경로 변수·숫자가 아닌 값·변수 없음 → 대상 없음 (drafts/{businessNumber} 값은 보지 않는다)")
    void noTarget() {
        assertThat(AccessDeniedAuditorTargets.of("/api/v1/companies/drafts/{businessNumber}",
                Map.of("businessNumber", "1234567890"))).isEqualTo(AuditTarget.none());
        assertThat(AccessDeniedAuditorTargets.of("/api/v1/companies/{id}", Map.of("id", "abc")))
                .isEqualTo(AuditTarget.none());
        assertThat(AccessDeniedAuditorTargets.of("/api/v1/files/{id}", Map.of("id", "5")))
                .isEqualTo(AuditTarget.none());
        assertThat(AccessDeniedAuditorTargets.of("/api/v1/admin/categories", Map.of()))
                .isEqualTo(AuditTarget.none());
    }

    @Test
    @DisplayName("패턴이 없으면 detail 도 없다 — 실제 URI 로 대체하지 않는다")
    void noPatternNoDetail() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/admin/users/15");

        AuditEntry entry = recordAndCapture(request, CommonErrorCode.FORBIDDEN);

        assertThat(entry.detail()).isNull();
        assertThat(entry.target()).isEqualTo(AuditTarget.none());
    }

    @Test
    @DisplayName("조립이 실패하면(IP 길이 초과) 예외 없이 끝나고 기록하지 않는다 — 로그에 요청 값 없음")
    void assemblyFailureIsSwallowed(CapturedOutput output) {
        String tooLongIp = "8".repeat(AuditEntry.IP_MAX_LENGTH + 1);
        MockHttpServletRequest request = request("PUT", "/api/v1/companies/{id}/tags", Map.of("id", "120"));
        request.setRemoteAddr(tooLongIp);

        assertThatCode(() -> auditor.record(request, CompanyErrorCode.COMPANY_ACCESS_DENIED)).doesNotThrowAnyException();

        verify(recorder, never()).recordIndependently(any());
        assertThat(output.getOut())
                .contains("감사 기록 조립 실패: action=ACCESS_DENIED, exception=IllegalArgumentException")
                .doesNotContain(tooLongIp);
    }

    @Test
    @DisplayName("기록 호출이 예외를 던져도 삼킨다 — 경계는 recordIndependently 호출까지 덮는다")
    void recorderFailureIsSwallowed() {
        doThrow(new IllegalStateException("boom")).when(recorder).recordIndependently(any());
        MockHttpServletRequest request = request("GET", "/api/v1/admin/users/{userId}", Map.of("userId", "15"));

        assertThatCode(() -> auditor.record(request, CommonErrorCode.FORBIDDEN)).doesNotThrowAnyException();
    }

    private AuditEntry recordAndCapture(MockHttpServletRequest request, project.plantly.global.exception.ErrorCode code) {
        auditor.record(request, code);
        ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(recorder).recordIndependently(captor.capture());
        return captor.getValue();
    }

    private static MockHttpServletRequest request(String method, String pattern, Map<String, String> variables) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/ignored");
        request.setRemoteAddr("203.0.113.9");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, variables);
        return request;
    }

    // 대상 판정만 따로 본다(요청 하나를 조립해 recorder 에 넘어간 대상을 꺼낸다).
    private static final class AccessDeniedAuditorTargets {
        static AuditTarget of(String pattern, Map<String, String> variables) {
            AuditRecorder recorder = mock(AuditRecorder.class);
            new AccessDeniedAuditor(recorder).record(request("GET", pattern, variables), CommonErrorCode.FORBIDDEN);
            ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
            verify(recorder).recordIndependently(captor.capture());
            return captor.getValue().target();
        }
    }
}
