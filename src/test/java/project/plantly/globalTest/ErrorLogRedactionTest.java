package project.plantly.globalTest;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import project.plantly.domain.audit.AccessDeniedAuditor;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 서버 오류 로그에 DB 예외 메시지(=실패한 행의 값)가 새지 않는가.
//
// Postgres 제약 위반은 "Detail: Failing row contains (...)" 로 행 전체를 메시지에 싣고, 스프링·Hibernate 는
// 그 메시지를 예외 체인의 거의 모든 층에 복사한다. 그래서 probe 는 실제 모양대로 세 층(Spring → Hibernate → JDBC)
// 모두에 같은 개인정보 문구를 넣고, 로그 어디에도 그 값이 없음과 추적에 쓸 것(클래스·SQLState·제약 이름·스택)은
// 남았음을 함께 본다 — 앞의 것만 보면 "로그를 아예 안 찍는" 회귀도 통과한다.
@ActiveProfiles("test")
@WebMvcTest(controllers = ErrorLogRedactionTest.ProbeController.class)
@Import(ErrorLogRedactionTest.ProbeController.class)
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("서버 오류 로그 - 예외 메시지의 개인정보를 남기지 않는다")
class ErrorLogRedactionTest {

    private static final String PHONE = "010-1234-5678";
    private static final String NAME = "홍길동";
    private static final String PG_MESSAGE = "ERROR: null value in column \"email\" violates not-null constraint\n"
            + "  Detail: Failing row contains (7, " + NAME + ", " + PHONE + ", null).";

    @Autowired
    private WebApplicationContext context;

    // GlobalExceptionHandler 의 생성자 의존성(권한 거절 감사). 이 테스트의 관심사가 아니므로 가짜로 둔다.
    @MockitoBean
    private AccessDeniedAuditor accessDeniedAuditor;

    private MockMvc mockMvc;

    @BeforeEach
    void setUpMockMvc() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    @DisplayName("예상치 못한 DB 예외(500)는 메시지 없이 클래스·SQLState·제약 이름·스택만 남긴다")
    void unexpectedDatabaseError(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/redaction-probe/constraint")).andExpect(status().isInternalServerError());

        assertThat(output.getAll())
                .doesNotContain(PHONE)
                .doesNotContain(NAME)
                .doesNotContain("Failing row")
                .contains("예상치 못한 서버 오류")
                .contains(DataIntegrityViolationException.class.getName())
                .contains("sqlState=23502")
                .contains("constraint=company_email_not_null")
                .contains("ProbeController.constraint");  // 스택 프레임은 남는다
    }

    @Test
    @DisplayName("5xx 가 선언된 예외도 메시지를 남기지 않는다")
    void declaredServerError(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/redaction-probe/declared-5xx")).andExpect(status().isServiceUnavailable());

        assertThat(output.getAll())
                .doesNotContain(PHONE)
                .contains(DeclaredServerErrorException.class.getName());
    }

    @Test
    @DisplayName("락 경합(409) 경고는 PG 메시지 원문 대신 SQLState 만 남긴다")
    void lockContention(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/redaction-probe/lock")).andExpect(status().isConflict());

        assertThat(output.getAll())
                .doesNotContain(PHONE)
                .contains("락 경합으로 요청을 거절했다")
                .contains("sqlState=55P03");
    }

    // --- 거절된 요청(4xx): 메시지에 요청 값이 실린다. 값은 없고 위치(필드 경로·파라미터 이름)는 남아야 한다. ---

    @Test
    @DisplayName("검증 실패(400)는 거절된 값 대신 필드:제약만 남긴다")
    void validationFailure(CapturedOutput output) throws Exception {
        mockMvc.perform(post("/redaction-probe/validate").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + NAME + "\",\"phone\":\"" + PHONE + "\"}"))
                .andExpect(status().isBadRequest());

        assertThat(output.getAll())
                .doesNotContain(PHONE)
                .doesNotContain(NAME)
                .contains("거절된 요청 (status=400)")
                .contains("email:Email")
                .contains("phone:Pattern");
    }

    @Test
    @DisplayName("목록 본문의 원소 검증 실패(400)도 값 대신 파라미터[인덱스].필드:제약만 남긴다")
    void listElementValidationFailure(CapturedOutput output) throws Exception {
        mockMvc.perform(post("/redaction-probe/validate-list").contentType(MediaType.APPLICATION_JSON)
                        .content("[{\"email\":\"ok@plantly.kr\",\"phone\":\"" + PHONE + "\"}]"))
                .andExpect(status().isBadRequest());

        assertThat(output.getAll())
                .doesNotContain(PHONE)
                .contains("forms[0].phone:Pattern");
    }

    @Test
    @DisplayName("JSON 변환 실패(400)는 변환 못 한 값 대신 JSON 경로만 남긴다")
    void unreadableJson(CapturedOutput output) throws Exception {
        mockMvc.perform(post("/redaction-probe/json").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"contacts\":[{\"since\":\"" + PHONE + "\"}]}"))
                .andExpect(status().isBadRequest());

        assertThat(output.getAll())
                .doesNotContain(PHONE)
                .contains("jsonPath=contacts[0].since");
    }

    @Test
    @DisplayName("파라미터 타입 불일치(400)는 값 대신 파라미터 이름·요구 타입만 남긴다")
    void typeMismatch(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/redaction-probe/typed").param("id", PHONE))
                .andExpect(status().isBadRequest());

        assertThat(output.getAll())
                .doesNotContain(PHONE)
                .contains("parameter=id requiredType=Long");
    }

    @Test
    @DisplayName("4xx 가 선언된 예외도 메시지를 남기지 않는다")
    void declaredClientError(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/redaction-probe/declared-4xx")).andExpect(status().isBadRequest());

        assertThat(output.getAll())
                .doesNotContain(PHONE)
                .contains(DeclaredClientErrorException.class.getName());
    }

    @RestController
    @RequestMapping("/redaction-probe")
    static class ProbeController {

        @GetMapping("/constraint")
        void constraint() {
            SQLException jdbc = new SQLException(PG_MESSAGE, "23502");
            ConstraintViolationException hibernate =
                    new ConstraintViolationException("could not execute statement [" + PG_MESSAGE + "]",
                            jdbc, "insert into ...", "company_email_not_null");
            throw new DataIntegrityViolationException("could not execute statement [" + PG_MESSAGE + "]", hibernate);
        }

        @GetMapping("/declared-5xx")
        void declared() {
            throw new DeclaredServerErrorException("upstream said: " + PHONE);
        }

        @GetMapping("/declared-4xx")
        void declaredClient() {
            throw new DeclaredClientErrorException("bad input: " + PHONE);
        }

        @PostMapping("/validate")
        void validate(@Valid @RequestBody ProbeForm form) {
        }

        @PostMapping("/validate-list")
        void validateList(@RequestBody List<@Valid ProbeForm> forms) {
        }

        @PostMapping("/json")
        void json(@RequestBody ProbeContacts body) {
        }

        @GetMapping("/typed")
        void typed(@RequestParam Long id) {
        }

        @GetMapping("/lock")
        void lock() {
            SQLException jdbc = new SQLException("ERROR: canceling statement due to lock timeout, row " + PHONE, "55P03");
            throw new CannotAcquireLockException("could not obtain lock: " + PHONE, jdbc);
        }
    }

    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    static class DeclaredServerErrorException extends RuntimeException {
        DeclaredServerErrorException(String message) {
            super(message);
        }
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    static class DeclaredClientErrorException extends RuntimeException {
        DeclaredClientErrorException(String message) {
            super(message);
        }
    }

    record ProbeForm(@Email String email, @Pattern(regexp = "[0-9]+") String phone) {
    }

    record ProbeContacts(List<ProbeContact> contacts) {
    }

    record ProbeContact(LocalDate since) {
    }
}
