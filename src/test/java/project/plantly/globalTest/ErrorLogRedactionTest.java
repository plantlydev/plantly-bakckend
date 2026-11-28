package project.plantly.globalTest;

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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import project.plantly.domain.audit.AccessDeniedAuditor;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
}
