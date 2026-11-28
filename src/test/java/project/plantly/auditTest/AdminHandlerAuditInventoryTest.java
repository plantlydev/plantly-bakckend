package project.plantly.auditTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import project.plantly.AcceptanceTest;

import java.util.Map;
import java.util.TreeMap;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

// 관리자 핸들러 인벤토리 고정(설계안 3절). @PreAuthorize("hasRole('ADMIN')") 핸들러를 전부 모아 아래 분류표와 정확히 같아야 통과한다.
// 관리자 API 를 추가·삭제·경로 변경하면 이 표를 고쳐야 하므로 "감사 대상인가"를 반드시 한 번 판단하게 된다.
//  - 값이 AuditAction 이름이면 그 행동으로 기록한다(실제 기록 여부는 AdminAuditPostgresTest 가 본다).
//  - NO_PERSONAL_DATA 는 기록하지 않는다: 관리자 회사 목록(카드에 개인정보 없음), 기준정보 조회·생성.
// 이 표는 분류를 고정할 뿐 기록 코드를 검증하지 않는다. 회사 수정 경로는 mutateAsAdmin 의 필수 action 인자가 누락을 컴파일 단계에서 막는다.
// 새 컨텍스트를 만들지 않으려고 인수 테스트 기반 클래스를 쓴다.
class AdminHandlerAuditInventoryTest extends AcceptanceTest {

    private static final String NO_PERSONAL_DATA = "NO_PERSONAL_DATA";
    private static final String ADMIN_ONLY = "hasRole('ADMIN')";

    private static final Map<String, String> EXPECTED = new TreeMap<>(Map.ofEntries(
            // 관리자 회사 — 쓰기
            entry("POST /api/v1/admin/companies", "COMPANY_CREATE"),
            entry("PATCH /api/v1/admin/companies/{id}", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/tags", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/materials", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/equipment", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/images", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/contacts", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/references", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/categories", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/industries", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/certifications", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/countries", "COMPANY_UPDATE"),
            entry("PUT /api/v1/admin/companies/{id}/regions", "COMPANY_UPDATE"),
            entry("PATCH /api/v1/admin/companies/{id}/visibility", "COMPANY_VISIBILITY_CHANGE"),
            entry("DELETE /api/v1/admin/companies/{id}", "COMPANY_DELETE"),
            entry("POST /api/v1/admin/companies/{id}/restore", "COMPANY_RESTORE"),
            entry("PATCH /api/v1/admin/companies/{id}/flags", "COMPANY_FLAGS_CHANGE"),
            entry("PATCH /api/v1/admin/companies/{id}/verification", "COMPANY_VERIFICATION_REVOKE"),
            // 관리자 회사 — 조회
            entry("GET /api/v1/admin/companies/{id}", "ADMIN_COMPANY_VIEW"),
            entry("GET /api/v1/admin/companies", NO_PERSONAL_DATA),
            // 관리자 회원 — 조회
            entry("GET /api/v1/admin/users/{userId}", "ADMIN_USER_VIEW"),
            entry("GET /api/v1/admin/users", "ADMIN_USER_LIST_VIEW"),
            // 기준정보
            entry("POST /api/v1/admin/categories", NO_PERSONAL_DATA),
            entry("GET /api/v1/admin/categories", NO_PERSONAL_DATA),
            entry("POST /api/v1/admin/certifications", NO_PERSONAL_DATA),
            entry("GET /api/v1/admin/certifications", NO_PERSONAL_DATA),
            entry("POST /api/v1/admin/industries", NO_PERSONAL_DATA),
            entry("GET /api/v1/admin/industries", NO_PERSONAL_DATA),
            entry("GET /api/v1/admin/domestic-regions", NO_PERSONAL_DATA)
    ));

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    @DisplayName("관리자 핸들러 전체가 감사 분류표와 정확히 같다 (29개)")
    void adminHandlersMatchAuditInventory() {
        Map<String, String> actual = new TreeMap<>();
        handlerMapping.getHandlerMethods().forEach((info, method) -> {
            if (isAdminOnly(method)) {
                keysOf(info).forEach(key -> actual.put(key, EXPECTED.getOrDefault(key, "미분류 — 표에 추가할 것")));
            }
        });

        assertThat(actual).isEqualTo(EXPECTED);
        assertThat(actual).hasSize(29);
    }

    private static boolean isAdminOnly(HandlerMethod method) {
        PreAuthorize preAuthorize = method.getMethodAnnotation(PreAuthorize.class);
        return preAuthorize != null && preAuthorize.value().contains(ADMIN_ONLY);
    }

    private static java.util.List<String> keysOf(RequestMappingInfo info) {
        return info.getMethodsCondition().getMethods().stream()
                .flatMap(httpMethod -> info.getPatternValues().stream().map(pattern -> httpMethod.name() + " " + pattern))
                .toList();
    }
}
