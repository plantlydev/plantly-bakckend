package project.plantly.auditTest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import project.plantly.companyTest.support.CompanyCreateRequestBuilder;
import project.plantly.companyTest.support.PostgresContainerTest;
import project.plantly.domain.audit.AuditAction;
import project.plantly.domain.audit.AuditActorType;
import project.plantly.domain.audit.AuditEntry;
import project.plantly.domain.audit.AuditLog;
import project.plantly.domain.audit.AuditLogRepository;
import project.plantly.domain.audit.AuditResult;
import project.plantly.domain.audit.AuditRetentionClass;
import project.plantly.domain.audit.AuditTargetType;
import project.plantly.domain.company.dto.AdminCompanyFlagsRequest;
import project.plantly.domain.company.dto.CompanyUpdateRequest;
import project.plantly.domain.company.entity.Address;
import project.plantly.domain.company.entity.Company;
import project.plantly.domain.company.entity.link.CompanyMember;
import project.plantly.domain.company.enums.CompanyVisibility;
import project.plantly.domain.company.exception.CompanyErrorCode;
import project.plantly.domain.company.repository.CompanyMemberRepository;
import project.plantly.domain.company.repository.CompanyRepository;
import project.plantly.domain.company.service.CompanyQueryService;
import project.plantly.domain.company.service.CompanyService;
import project.plantly.domain.company.service.CompanyUpdateService;
import project.plantly.domain.user.User;
import project.plantly.domain.user.UserService;
import project.plantly.domain.user.dto.response.AdminUserListResponse;
import project.plantly.domain.user.enums.UserRole;
import project.plantly.domain.user.repository.UserRepository;
import project.plantly.global.PageResponse;
import project.plantly.global.exception.BusinessException;
import project.plantly.global.security.UserPrincipal;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 감사 로그 2단계 — 관리자 쓰기·조회와 권한 거절을 실제 Postgres 로 확인한다.
//  - 회사 변경 경로는 검색 도큐먼트 갱신(ON CONFLICT 등)이 Postgres 전용이라 H2 로 돌릴 수 없다.
//  - 관리자 조회 3개는 readOnly 를 덮어야 Postgres 에서 INSERT 가 된다 — 여기서 성공하는 것이 그 회귀 테스트다.
//  - 클래스에 @Transactional 을 두지 않는다. 테스트 트랜잭션에 합류하면 서비스의 readOnly·롤백이 드러나지 않는다.
//  - 싱글톤 컨테이너를 다른 테스트와 공유하므로 시작 시점의 최대 id 이후 행만 보고, 끝나면 만든 행을 지운다.
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("감사 로그 2단계: 관리자 쓰기·조회·권한 거절 (Postgres)")
class AdminAuditPostgresTest extends PostgresContainerTest {

    private static final String ADMIN_IP = "198.51.100.10";
    // AuditEntry.IP_MAX_LENGTH(45)를 넘는 주소. 감사 기록 조립을 실제 코드 경로에서 실패시키는 데 쓴다.
    private static final String TOO_LONG_IP = "9".repeat(AuditEntry.IP_MAX_LENGTH + 1);

    @Autowired WebApplicationContext context;
    @Autowired CompanyService companyService;
    @Autowired CompanyUpdateService updateService;
    @Autowired CompanyQueryService queryService;
    @Autowired UserService userService;
    @Autowired CompanyRepository companyRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired UserRepository userRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;
    private long auditIdBaseline;
    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> companyIds = new ArrayList<>();

    private String tag;
    private User admin;
    private User member;
    private User owner;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        auditIdBaseline = jdbcTemplate.queryForObject("select coalesce(max(id), 0) from audit_log", Long.class);
        tag = UUID.randomUUID().toString().substring(0, 8);
        admin = saveUser("admin", UserRole.ADMIN);
        member = saveUser("member", UserRole.MEMBER);
        owner = saveUser("owner", UserRole.MEMBER);
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
        jdbcTemplate.update("delete from audit_log where id > ?", auditIdBaseline);
        List<String> companyTables = jdbcTemplate.queryForList("""
                select table_name from information_schema.columns
                where table_schema = current_schema() and column_name = 'company_id' and table_name <> 'company'
                """, String.class);
        for (Long companyId : companyIds) {
            companyTables.forEach(table -> jdbcTemplate.update("delete from " + table + " where company_id = ?", companyId));
            jdbcTemplate.update("delete from company where id = ?", companyId);
        }
        userIds.forEach(userRepository::deleteById);
    }

    // ===== 관리자 쓰기 7종 =====

    @Test
    @DisplayName("관리자 쓰기 7종은 각각 1행 — 관리자·ADMIN 분류·회사 대상·SUCCESS·detail 없음·요청 IP")
    void adminWrites_recordOneRowEach() {
        actAsAdminFrom(ADMIN_IP);

        Long companyId = track(companyService.createByAdmin(admin.getId(), CompanyCreateRequestBuilder.aRequest().build()));
        updateService.updateBasicInfoByAdmin(companyId, basicInfo("https://youtu.be/audit"));
        updateService.replaceTagsByAdmin(companyId, List.of("감사태그"));
        updateService.changeVisibilityByAdmin(companyId, CompanyVisibility.PRIVATE);
        updateService.changeFlagsByAdmin(companyId, new AdminCompanyFlagsRequest(null, true, null));
        updateService.revokeBusinessVerificationByAdmin(companyId, "사칭 신고");
        updateService.deleteByAdmin(companyId);
        updateService.restoreByAdmin(companyId);

        List<AuditLog> rows = newRows();
        assertThat(rows).extracting(AuditLog::getAction).containsExactly(
                AuditAction.COMPANY_CREATE,
                AuditAction.COMPANY_UPDATE,
                AuditAction.COMPANY_UPDATE,
                AuditAction.COMPANY_VISIBILITY_CHANGE,
                AuditAction.COMPANY_FLAGS_CHANGE,
                AuditAction.COMPANY_VERIFICATION_REVOKE,
                AuditAction.COMPANY_DELETE,
                AuditAction.COMPANY_RESTORE);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getActorType()).isEqualTo(AuditActorType.ADMIN);
            assertThat(row.getActorUserId()).isEqualTo(admin.getId());
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.ADMIN);
            assertThat(row.getTargetType()).isEqualTo(AuditTargetType.COMPANY);
            assertThat(row.getTargetId()).isEqualTo(companyId);
            assertThat(row.getResult()).isEqualTo(AuditResult.SUCCESS);
            assertThat(row.getErrorCode()).isNull();
            assertThat(row.getDetail()).isNull();
            assertThat(row.getIp()).isEqualTo(ADMIN_IP);
        });
    }

    @Test
    @DisplayName("관리자 쓰기가 실패해 롤백되면 행이 없다 — 인증 회사 대표자명 수정·없는 회사")
    void adminWriteFailure_noRow() {
        Long companyId = saveCompany(true);
        actAsAdminFrom(ADMIN_IP);

        CompanyUpdateRequest touchCeo = new CompanyUpdateRequest(null, "다른대표", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> updateService.updateBasicInfoByAdmin(companyId, touchCeo))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CompanyErrorCode.VERIFIED_FIELD_NOT_EDITABLE);
        assertThatThrownBy(() -> updateService.deleteByAdmin(Long.MAX_VALUE))
                .isInstanceOf(BusinessException.class);

        assertThat(newRows()).isEmpty();
    }

    @Test
    @DisplayName("감사 기록이 실패하면 관리자 쓰기도 롤백된다 — 500, 공개 범위 그대로, 행 없음")
    void auditFailure_rollsBackAdminWrite() throws Exception {
        Long companyId = saveCompany(false);

        mockMvc.perform(patch("/api/v1/admin/companies/{id}/visibility", companyId)
                        .with(as(admin)).with(csrf()).with(remoteAddr(TOO_LONG_IP))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visibility\":\"PRIVATE\"}"))
                .andExpect(status().isInternalServerError());

        assertThat(companyRepository.findById(companyId).orElseThrow().getVisibility())
                .isEqualTo(CompanyVisibility.PUBLIC);
        assertThat(newRows()).isEmpty();
    }

    // ===== 관리자 조회 3개 (readOnly 덮기 회귀 포함) =====

    @Test
    @DisplayName("관리자 조회 3개가 Postgres 에서 성공하고 행을 남긴다 — 회사·회원 대상, 목록은 응답 순서의 id")
    void adminReads_recordRows() {
        Long companyId = saveCompany(false);
        actAsAdminFrom(ADMIN_IP);

        queryService.getForAdmin(companyId);
        userService.getUserDetailForAdmin(member.getId());
        PageResponse<AdminUserListResponse> page = userService.getUserListForAdmin(null, PageRequest.of(0, 100));

        List<AuditLog> rows = newRows();
        assertThat(rows).extracting(AuditLog::getAction).containsExactly(
                AuditAction.ADMIN_COMPANY_VIEW, AuditAction.ADMIN_USER_VIEW, AuditAction.ADMIN_USER_LIST_VIEW);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getActorType()).isEqualTo(AuditActorType.ADMIN);
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.ADMIN);
            assertThat(row.getResult()).isEqualTo(AuditResult.SUCCESS);
            assertThat(row.getIp()).isEqualTo(ADMIN_IP);
        });

        assertThat(rows.get(0).getTargetType()).isEqualTo(AuditTargetType.COMPANY);
        assertThat(rows.get(0).getTargetId()).isEqualTo(companyId);
        assertThat(rows.get(0).getDetail()).isNull();

        assertThat(rows.get(1).getTargetType()).isEqualTo(AuditTargetType.USER);
        assertThat(rows.get(1).getTargetId()).isEqualTo(member.getId());
        assertThat(rows.get(1).getDetail()).isNull();

        String expectedIds = page.getContent().stream()
                .map(user -> String.valueOf(user.id()))
                .collect(Collectors.joining(",", "ids=", ""));
        assertThat(page.getContent()).extracting(AdminUserListResponse::id)
                .contains(admin.getId(), member.getId(), owner.getId());
        assertThat(rows.get(2).getTargetType()).isNull();
        assertThat(rows.get(2).getTargetId()).isNull();
        assertThat(rows.get(2).getDetail()).isEqualTo(expectedIds);
    }

    @Test
    @DisplayName("빈 페이지의 회원 목록 조회도 조회 사실로 남는다 — detail 은 ids=")
    void adminUserList_emptyPage() {
        actAsAdminFrom(ADMIN_IP);

        PageResponse<AdminUserListResponse> page = userService.getUserListForAdmin(null, PageRequest.of(100_000, 30));

        assertThat(page.getContent()).isEmpty();
        assertThat(newRows()).singleElement().satisfies(row -> {
            assertThat(row.getAction()).isEqualTo(AuditAction.ADMIN_USER_LIST_VIEW);
            assertThat(row.getDetail()).isEqualTo("ids=");
        });
    }

    @Test
    @DisplayName("감사 기록이 실패하면 관리자 조회 응답도 막힌다 — 500, 데이터 없음, 행 없음")
    void auditFailure_blocksAdminRead() throws Exception {
        Long companyId = saveCompany(false);

        mockMvc.perform(get("/api/v1/admin/companies/{id}", companyId)
                        .with(as(admin)).with(remoteAddr(TOO_LONG_IP)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.data").doesNotExist());

        assertThat(newRows()).isEmpty();
    }

    @Test
    @DisplayName("관리자 조회 대상이 없으면(404) 조회 행도 거절 행도 없다")
    void adminRead_notFound_noRow() throws Exception {
        mockMvc.perform(get("/api/v1/admin/companies/{id}", Long.MAX_VALUE).with(as(admin)))
                .andExpect(status().isNotFound());

        assertThat(newRows()).isEmpty();
    }

    // ===== 권한 거절 — 실제 GlobalExceptionHandler 경유 =====

    @Test
    @DisplayName("회원이 관리자 API 를 부르면 403 + ACCESS_DENIED 행 — 회원·MEMBER 분류, 대상 회원, 경로 패턴")
    void memberCallsAdminApi_recorded() throws Exception {
        mockMvc.perform(get("/api/v1/admin/users/{userId}", admin.getId())
                        .with(as(member)).with(remoteAddr(ADMIN_IP)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        assertThat(newRows()).singleElement().satisfies(row -> {
            assertThat(row.getAction()).isEqualTo(AuditAction.ACCESS_DENIED);
            assertThat(row.getActorType()).isEqualTo(AuditActorType.USER);
            assertThat(row.getActorUserId()).isEqualTo(member.getId());
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.MEMBER);
            assertThat(row.getTargetType()).isEqualTo(AuditTargetType.USER);
            assertThat(row.getTargetId()).isEqualTo(admin.getId());
            assertThat(row.getResult()).isEqualTo(AuditResult.FAILURE);
            assertThat(row.getErrorCode()).isEqualTo("FORBIDDEN");
            assertThat(row.getIp()).isEqualTo(ADMIN_IP);
            assertThat(row.getDetail()).isEqualTo("GET /api/v1/admin/users/{userId}");
        });
    }

    @Test
    @DisplayName("남의 회사를 수정하면 403 + ACCESS_DENIED 행 — 대상 회사, COMPANY_ACCESS_DENIED, 실제 URI 가 아닌 패턴")
    void strangerMutatesCompany_recorded() throws Exception {
        Long companyId = saveCompany(false);

        mockMvc.perform(put("/api/v1/companies/{id}/tags", companyId)
                        .with(as(member)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[\"남의태그\"]"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("COMPANY_ACCESS_DENIED"));

        assertThat(newRows()).singleElement().satisfies(row -> {
            assertThat(row.getAction()).isEqualTo(AuditAction.ACCESS_DENIED);
            assertThat(row.getActorUserId()).isEqualTo(member.getId());
            assertThat(row.getTargetType()).isEqualTo(AuditTargetType.COMPANY);
            assertThat(row.getTargetId()).isEqualTo(companyId);
            assertThat(row.getErrorCode()).isEqualTo("COMPANY_ACCESS_DENIED");
            assertThat(row.getDetail()).isEqualTo("PUT /api/v1/companies/{id}/tags");
        });
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from company_tag where company_id = ?", Integer.class, companyId)).isZero();
    }

    @Test
    @DisplayName("감사 기록 조립이 실패해도 403 응답은 그대로 — 관리자 API 거절·남의 회사 거절 모두, 행 없음, 로그에 IP 없음")
    void auditAssemblyFailure_keeps403(CapturedOutput output) throws Exception {
        Long companyId = saveCompany(false);

        mockMvc.perform(get("/api/v1/admin/users/{userId}", admin.getId())
                        .with(as(member)).with(remoteAddr(TOO_LONG_IP)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(put("/api/v1/companies/{id}/tags", companyId)
                        .with(as(member)).with(csrf()).with(remoteAddr(TOO_LONG_IP))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[\"남의태그\"]"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("COMPANY_ACCESS_DENIED"));

        assertThat(newRows()).isEmpty();
        assertThat(output.getOut()).contains("감사 기록 조립 실패: action=ACCESS_DENIED");
        assertThat(output.getOut()).doesNotContain(TOO_LONG_IP);
    }

    // ===== 개인정보 미기록 =====

    @Test
    @DisplayName("관리자 수정·조회·거절 뒤 감사 행의 문자열 칸에 요청·응답의 개인정보가 없다")
    void noPersonalDataInRows() throws Exception {
        String ceoName = "대표" + tag;
        String reason = "사유" + tag;
        Long companyId = saveCompany(false);
        actAsAdminFrom(ADMIN_IP);

        updateService.updateBasicInfoByAdmin(companyId, new CompanyUpdateRequest("회사" + tag, ceoName, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null));
        updateService.revokeBusinessVerificationByAdmin(companyId, reason);
        queryService.getForAdmin(companyId);
        userService.getUserDetailForAdmin(member.getId());
        userService.getUserListForAdmin(null, PageRequest.of(0, 100));
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
        mockMvc.perform(get("/api/v1/admin/users/{userId}", owner.getId()).with(as(member)))
                .andExpect(status().isForbidden());

        Company company = companyRepository.findById(companyId).orElseThrow();
        List<String> secrets = Stream.of(ceoName, reason, "회사" + tag, company.getBusinessNumber(),
                        member.getEmail(), member.getName(), owner.getEmail(), owner.getName(),
                        admin.getEmail(), admin.getName())
                .filter(value -> value != null && !value.isBlank())
                .toList();

        List<AuditLog> rows = newRows();
        assertThat(rows).hasSize(6);
        for (AuditLog row : rows) {
            String strings = String.join("|", String.valueOf(row.getErrorCode()), String.valueOf(row.getIp()),
                    String.valueOf(row.getDetail()));
            secrets.forEach(secret -> assertThat(strings).doesNotContain(secret));
        }
    }

    // ===== 도우미 =====

    private User saveUser(String role, UserRole userRole) {
        User user = userRepository.save(User.builder()
                .email(role + "-" + tag + "@audit.test").password("encoded").name(role + "이름" + tag)
                .userRole(userRole).build());
        userIds.add(user.getId());
        return user;
    }

    // owner 소유의 회사. verified 면 국세청 인증 회사(대표자명 수정 불가).
    private Long saveCompany(boolean verified) {
        // 싱글톤 컨테이너를 공유하므로 활성 사업자번호 유니크에 걸리지 않게 매번 새로 뽑는다.
        String businessNumber = String.format("%06d%04d",
                ThreadLocalRandom.current().nextInt(1_000_000), ThreadLocalRandom.current().nextInt(10_000));
        Company company = Company.createByUser(owner.getId(), businessNumber, "감사회사" + tag, "홍길동",
                null, Address.of("06236", "서울 강남구", null, "테헤란로 1"),
                null, "logo", null, "요약", "본문", null, null, null, null, null, null);
        if (verified) {
            company.markBusinessVerified(LocalDateTime.now().minusDays(1));
        }
        Long companyId = track(companyRepository.save(company).getId());
        memberRepository.save(CompanyMember.owner(companyId, owner.getId()));
        return companyId;
    }

    private Long track(Long companyId) {
        companyIds.add(companyId);
        return companyId;
    }

    // 서비스를 직접 부를 때: 관리자 SecurityContext + 요청 IP(RequestContextHolder)를 채운다.
    private void actAsAdminFrom(String ip) {
        SecurityContextHolder.getContext().setAuthentication(tokenOf(admin));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(ip);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static Authentication tokenOf(User user) {
        UserPrincipal principal = new UserPrincipal(user);
        return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
    }

    private static RequestPostProcessor as(User user) {
        return authentication(tokenOf(user));
    }

    private static RequestPostProcessor remoteAddr(String ip) {
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }

    private static CompanyUpdateRequest basicInfo(String videoUrl) {
        return new CompanyUpdateRequest(null, null, null, null, null, null, null, null, null, null, null, null, null,
                videoUrl, null, null, null, null);
    }

    private List<AuditLog> newRows() {
        return auditLogRepository.findAll().stream()
                .filter(row -> row.getId() > auditIdBaseline)
                .sorted((a, b) -> Long.compare(a.getId(), b.getId()))
                .toList();
    }
}
