package project.plantly.auditTest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
import project.plantly.domain.company.dto.CompanyUpdateRequest;
import project.plantly.domain.company.entity.Address;
import project.plantly.domain.company.entity.Company;
import project.plantly.domain.company.entity.CompanyVerification;
import project.plantly.domain.company.entity.link.CompanyMember;
import project.plantly.domain.company.enums.CompanyVisibility;
import project.plantly.domain.company.exception.CompanyErrorCode;
import project.plantly.domain.company.repository.CompanyMemberRepository;
import project.plantly.domain.company.repository.CompanyRepository;
import project.plantly.domain.company.repository.CompanyVerificationRepository;
import project.plantly.domain.company.service.CompanyService;
import project.plantly.domain.company.service.CompanyUpdateService;
import project.plantly.domain.company.service.CompanyVerificationWriter;
import project.plantly.domain.user.User;
import project.plantly.domain.user.enums.UserRole;
import project.plantly.domain.user.repository.UserRepository;
import project.plantly.domain.user.withdrawal.WithdrawalService;
import project.plantly.global.exception.BusinessException;
import project.plantly.global.security.UserPrincipal;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 감사 로그 3단계 — 소유자(회원) 회사 등록·수정·공개 전환·삭제·재인증과 탈퇴 시 소유 회사 삭제를 실제 Postgres 로 확인한다.
//  - 회사 변경 경로는 검색 도큐먼트 갱신(ON CONFLICT 등)이 Postgres 전용이라 H2 로 돌릴 수 없다(2단계와 같은 이유).
//  - 클래스에 @Transactional 을 두지 않는다. 테스트 트랜잭션에 합류하면 서비스의 롤백이 드러나지 않는다.
//  - 싱글톤 컨테이너를 다른 테스트와 공유하므로 시작 시점의 최대 id 이후 행만 보고, 끝나면 만든 행을 지운다.
@DisplayName("감사 로그 3단계: 소유자 회사 변경 (Postgres)")
class UserCompanyAuditPostgresTest extends PostgresContainerTest {

    private static final String OWNER_IP = "203.0.113.20";
    private static final String TOO_LONG_IP = "9".repeat(AuditEntry.IP_MAX_LENGTH + 1);

    @Autowired WebApplicationContext context;
    @Autowired CompanyService companyService;
    @Autowired CompanyUpdateService updateService;
    @Autowired CompanyVerificationWriter verificationWriter;
    @Autowired WithdrawalService withdrawalService;
    @Autowired CompanyRepository companyRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired CompanyVerificationRepository verificationRepository;
    @Autowired UserRepository userRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;
    private long auditIdBaseline;
    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> companyIds = new ArrayList<>();

    private String tag;
    private User owner;
    private User admin;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        auditIdBaseline = jdbcTemplate.queryForObject("select coalesce(max(id), 0) from audit_log", Long.class);
        tag = UUID.randomUUID().toString().substring(0, 8);
        owner = saveUser("owner", UserRole.MEMBER);
        admin = saveUser("admin", UserRole.ADMIN);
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
        userIds.forEach(userId -> jdbcTemplate.update("delete from company_verification where user_id = ?", userId));
        userIds.forEach(userRepository::deleteById);
    }

    @Test
    @DisplayName("소유자 등록·수정·컬렉션·공개 전환·삭제·재인증은 각각 1행 — 회원·MEMBER 분류·회사 대상·SUCCESS·detail 없음·요청 IP")
    void ownerWrites_recordOneRowEach() {
        actAs(owner, OWNER_IP);

        Long companyId = track(companyService.createByUser(owner.getId(),
                CompanyCreateRequestBuilder.aRequest().buildMy(issueVerification())));
        updateService.updateBasicInfoByUser(companyId, owner.getId(), basicInfo("https://youtu.be/owner"));
        updateService.replaceTagsByUser(companyId, owner.getId(), List.of("소유자태그"));
        updateService.changeVisibilityByUser(companyId, owner.getId(), CompanyVisibility.PRIVATE);
        verificationWriter.applyReverification(owner.getId(), companyId, "홍길동", LocalDate.of(2020, 1, 1),
                LocalDateTime.now());
        updateService.deleteByUser(companyId, owner.getId());

        List<AuditLog> rows = newRows();
        assertThat(rows).extracting(AuditLog::getAction).containsExactly(
                AuditAction.COMPANY_CREATE,
                AuditAction.COMPANY_UPDATE,
                AuditAction.COMPANY_UPDATE,
                AuditAction.COMPANY_VISIBILITY_CHANGE,
                AuditAction.BUSINESS_REVERIFY,
                AuditAction.COMPANY_DELETE);
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getActorType()).isEqualTo(AuditActorType.USER);
            assertThat(row.getActorUserId()).isEqualTo(owner.getId());
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.MEMBER);
            assertThat(row.getTargetType()).isEqualTo(AuditTargetType.COMPANY);
            assertThat(row.getTargetId()).isEqualTo(companyId);
            assertThat(row.getResult()).isEqualTo(AuditResult.SUCCESS);
            assertThat(row.getErrorCode()).isNull();
            assertThat(row.getDetail()).isNull();
            assertThat(row.getIp()).isEqualTo(OWNER_IP);
        });
    }

    @Test
    @DisplayName("이미 삭제된 회사를 소유자가 다시 삭제하면(멱등 성공) 행이 늘지 않는다")
    void repeatedOwnerDelete_recordsOnce() {
        Long companyId = saveCompany(false);
        actAs(owner, OWNER_IP);

        updateService.deleteByUser(companyId, owner.getId());
        updateService.deleteByUser(companyId, owner.getId());

        assertThat(newRows()).extracting(AuditLog::getAction).containsExactly(AuditAction.COMPANY_DELETE);
    }

    @Test
    @DisplayName("소유자 수정이 실패해 롤백되면 행이 없다 — 인증 회사 대표자명 수정(VERIFIED_FIELD_NOT_EDITABLE)·요청 검증 실패")
    void ownerWriteFailure_noRow() throws Exception {
        Long companyId = saveCompany(true);
        actAs(owner, OWNER_IP);

        CompanyUpdateRequest touchCeo = new CompanyUpdateRequest(null, "다른대표", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> updateService.updateBasicInfoByUser(companyId, owner.getId(), touchCeo))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CompanyErrorCode.VERIFIED_FIELD_NOT_EDITABLE);

        mockMvc.perform(put("/api/v1/companies/{id}/tags", companyId)
                        .with(as(owner)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("[\"" + "가".repeat(21) + "\"]"))
                .andExpect(status().isBadRequest());

        assertThat(newRows()).isEmpty();
    }

    @Test
    @DisplayName("감사 기록이 실패하면 소유자 수정도 롤백된다 — 500, 공개 범위 그대로, 행 없음")
    void auditFailure_rollsBackOwnerWrite() throws Exception {
        Long companyId = saveCompany(false);

        mockMvc.perform(patch("/api/v1/companies/{id}/visibility", companyId)
                        .with(as(owner)).with(csrf()).with(remoteAddr(TOO_LONG_IP))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visibility\":\"PRIVATE\"}"))
                .andExpect(status().isInternalServerError());

        assertThat(companyRepository.findById(companyId).orElseThrow().getVisibility())
                .isEqualTo(CompanyVisibility.PUBLIC);
        assertThat(newRows()).isEmpty();
    }

    @Test
    @DisplayName("같은 회사에 관리자·소유자·관리자 순으로 수정하면 id 순서가 수정 순서와 같다 — actor_type 이 교대로 나온다")
    void mixedWriters_idOrderFollowsWriteOrder() {
        Long companyId = saveCompany(false);

        actAs(admin, OWNER_IP);
        updateService.replaceTagsByAdmin(companyId, List.of("관리자1"));
        actAs(owner, OWNER_IP);
        updateService.replaceTagsByUser(companyId, owner.getId(), List.of("소유자"));
        actAs(admin, OWNER_IP);
        updateService.replaceTagsByAdmin(companyId, List.of("관리자2"));

        List<AuditLog> rows = newRows();
        assertThat(rows).extracting(AuditLog::getActorType)
                .containsExactly(AuditActorType.ADMIN, AuditActorType.USER, AuditActorType.ADMIN);
        assertThat(rows).extracting(AuditLog::getRetentionClass)
                .containsExactly(AuditRetentionClass.ADMIN, AuditRetentionClass.MEMBER, AuditRetentionClass.ADMIN);
        assertThat(rows).extracting(AuditLog::getTargetId).containsOnly(companyId);
    }

    @Test
    @DisplayName("탈퇴: 살아 있던 소유 회사만 COMPANY_DELETE, 이어서 WITHDRAWAL 1행 — 이미 삭제된 회사는 행 없음")
    void withdrawal_recordsLiveCompanyDeletesThenWithdrawal() {
        Long liveCompanyId = saveCompany(false);
        Long deletedCompanyId = saveCompany(false);
        actAs(owner, OWNER_IP);
        updateService.deleteByUser(deletedCompanyId, owner.getId());
        long beforeWithdrawal = newRows().get(0).getId();

        withdrawalService.withdraw(owner.getId());

        List<AuditLog> rows = newRows().stream().filter(row -> row.getId() > beforeWithdrawal).toList();
        assertThat(rows).extracting(AuditLog::getAction, AuditLog::getTargetType, AuditLog::getTargetId)
                .containsExactly(
                        tuple(AuditAction.COMPANY_DELETE, AuditTargetType.COMPANY, liveCompanyId),
                        tuple(AuditAction.WITHDRAWAL, AuditTargetType.USER, owner.getId()));
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.getActorType()).isEqualTo(AuditActorType.USER);
            assertThat(row.getActorUserId()).isEqualTo(owner.getId());
            assertThat(row.getRetentionClass()).isEqualTo(AuditRetentionClass.MEMBER);
            assertThat(row.getResult()).isEqualTo(AuditResult.SUCCESS);
        });
    }

    @Test
    @DisplayName("탈퇴가 거절되면(관리자) 행이 없다")
    void rejectedWithdrawal_noRow() {
        actAs(admin, OWNER_IP);

        assertThatThrownBy(() -> withdrawalService.withdraw(admin.getId())).isInstanceOf(BusinessException.class);

        assertThat(newRows()).isEmpty();
    }

    @Test
    @DisplayName("행에 대표자명·회사명·사업자번호·이메일·이름이 없다")
    void noPersonalDataInRows() {
        actAs(owner, OWNER_IP);
        Long companyId = track(companyService.createByUser(owner.getId(),
                CompanyCreateRequestBuilder.aRequest().buildMy(issueVerification())));
        String ceoName = "대표" + tag;
        verificationWriter.applyReverification(owner.getId(), companyId, ceoName, LocalDate.of(2020, 1, 1),
                LocalDateTime.now());
        updateService.updateBasicInfoByUser(companyId, owner.getId(), basicInfo("https://youtu.be/pii"));

        Company company = companyRepository.findById(companyId).orElseThrow();
        List<String> secrets = Stream.of(ceoName, company.getCompanyName(), company.getBusinessNumber(),
                        owner.getEmail(), owner.getName())
                .filter(value -> value != null && !value.isBlank())
                .toList();

        List<AuditLog> rows = newRows();
        assertThat(rows).hasSize(3);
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

    // owner 의 사용 가능한 선행 인증(국세청 통과분). 싱글톤 컨테이너를 공유하므로 사업자번호는 매번 새로 뽑는다.
    private Long issueVerification() {
        return verificationRepository.save(CompanyVerification.issue(owner.getId(), randomBusinessNumber(), "홍길동",
                LocalDate.of(2020, 1, 1), LocalDateTime.now(), Duration.ofDays(7))).getId();
    }

    // owner 소유의 회사. verified 면 국세청 인증 회사(대표자명 수정 불가).
    private Long saveCompany(boolean verified) {
        Company company = Company.createByUser(owner.getId(), randomBusinessNumber(), "감사회사" + tag, "홍길동",
                null, Address.of("06236", "서울 강남구", null, "테헤란로 1"),
                null, "logo", null, "요약", "본문", null, null, null, null, null, null);
        if (verified) {
            company.markBusinessVerified(LocalDateTime.now().minusDays(1));
        }
        Long companyId = track(companyRepository.save(company).getId());
        memberRepository.save(CompanyMember.owner(companyId, owner.getId()));
        return companyId;
    }

    private static String randomBusinessNumber() {
        return String.format("%06d%04d",
                ThreadLocalRandom.current().nextInt(1_000_000), ThreadLocalRandom.current().nextInt(10_000));
    }

    private Long track(Long companyId) {
        companyIds.add(companyId);
        return companyId;
    }

    // 서비스를 직접 부를 때: SecurityContext + 요청 IP(RequestContextHolder)를 채운다.
    private void actAs(User user, String ip) {
        SecurityContextHolder.getContext().setAuthentication(tokenOf(user));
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
