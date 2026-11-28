package project.plantly.domain.audit;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerMapping;
import project.plantly.global.exception.ErrorCode;

import java.util.Map;

// 권한 거절(ACCESS_DENIED)을 독립 기록으로 남긴다. GlobalExceptionHandler 의 두 지점(설계안 3절)이 부른다.
//
// fail-open 경계: 요청 정보 추출 · 대상 판정 · AuditEntry 조립 · recordIndependently 호출 전체를 하나의 try 안에 둔다.
// recordIndependently 는 저장·커밋 예외만 삼킨다. 그 앞의 조립(행위자 불변식, IP·detail 검증 등)에서 예외가 나면
// @ExceptionHandler 자체가 실패해 원래 예외가 다시 던져지고, 403 대신 다른 형식의 응답이나 500 이 나간다.
// 요청은 이미 거절됐으므로 기록을 위해 응답을 바꿀 이유가 없다 — 기록을 잃고 ERROR 로그만 남긴다.
// 이 경계는 독립 기록 경로에만 있다. 변경·조회의 record()(MANDATORY)는 fail-closed 그대로다.
@Slf4j
@Component
@RequiredArgsConstructor
public class AccessDeniedAuditor {

    private static final String COMPANY_ID_SEGMENT = "/companies/{id}";

    private final AuditRecorder auditRecorder;

    public void record(HttpServletRequest request, ErrorCode errorCode) {
        try {
            AuditEntry entry = AuditEntry.failure(
                    AuditActor.current(),
                    AuditAction.ACCESS_DENIED,
                    targetOf(request),
                    errorCode.name(),
                    request.getRemoteAddr(),
                    detailOf(request));
            auditRecorder.recordIndependently(entry);
        } catch (RuntimeException e) {
            // 예외 객체·메시지는 넘기지 않는다(AuditRecorder 와 같은 원칙 — 요청 값이 메시지에 섞일 수 있다).
            log.error("감사 기록 조립 실패: action={}, exception={}, rootCause={}",
                    AuditAction.ACCESS_DENIED,
                    e.getClass().getSimpleName(),
                    NestedExceptionUtils.getMostSpecificCause(e).getClass().getSimpleName());
        }
    }

    // 경로 변수로 대상을 정한다. userId → 회원, 회사 경로의 id → 회사, 그 밖(또는 숫자가 아님)은 대상 없음.
    // 다른 경로 변수(예: drafts/{businessNumber})는 값이 개인정보일 수 있어 보지 않는다.
    private static AuditTarget targetOf(HttpServletRequest request) {
        Map<?, ?> variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> map
                ? map : Map.of();
        String pattern = bestMatchingPattern(request);

        Long userId = parseId(variables.get("userId"));
        if (userId != null) {
            return AuditTarget.user(userId);
        }
        Long companyId = parseId(variables.get("id"));
        if (companyId != null && pattern != null && pattern.contains(COMPANY_ID_SEGMENT)) {
            return AuditTarget.company(companyId);
        }
        return AuditTarget.none();
    }

    // 실제 URI 가 아니라 경로 패턴만 남긴다. 패턴이 없으면(이론상) detail 도 없다 — 실제 URI 로 대체하지 않는다.
    private static AuditDetail detailOf(HttpServletRequest request) {
        String pattern = bestMatchingPattern(request);
        if (pattern == null) {
            return null;
        }
        return AuditDetail.deniedRequest(request.getMethod(), pattern);
    }

    private static String bestMatchingPattern(HttpServletRequest request) {
        return request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern
                ? pattern : null;
    }

    private static Long parseId(Object value) {
        if (!(value instanceof String text)) {
            return null;
        }
        try {
            return Long.valueOf(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
