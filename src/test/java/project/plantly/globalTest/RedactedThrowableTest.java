package project.plantly.globalTest;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import project.plantly.global.logging.RedactedThrowable;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RedactedThrowable - 메시지만 걷어내고 추적 정보는 남긴다")
class RedactedThrowableTest {

    private static final String SECRET = "Failing row contains (홍길동, 010-1234-5678)";

    @Test
    @DisplayName("체인의 모든 층에서 메시지를 버리고 원래 클래스·SQLState·제약 이름·스택을 옮긴다")
    void redactsWholeChain() {
        SQLException jdbc = new SQLException(SECRET, "23505");
        ConstraintViolationException hibernate = new ConstraintViolationException(SECRET, jdbc, "insert", "uk_company_name");
        DataIntegrityViolationException spring = new DataIntegrityViolationException(SECRET, hibernate);

        Throwable redacted = RedactedThrowable.of(spring);

        assertThat(redacted.getMessage()).isEqualTo(DataIntegrityViolationException.class.getName());
        assertThat(redacted.getStackTrace()).isEqualTo(spring.getStackTrace());
        assertThat(redacted.getCause().getMessage())
                .isEqualTo(ConstraintViolationException.class.getName() + " [sqlState=23505, constraint=uk_company_name]");
        assertThat(redacted.getCause().getCause().getMessage())
                .isEqualTo(SQLException.class.getName() + " [sqlState=23505]");
        assertThat(redacted.getCause().getCause().getCause()).isNull();

        for (Throwable t = redacted; t != null; t = t.getCause()) {
            assertThat(t.getMessage()).doesNotContain("Failing row");
            assertThat(t.toString()).doesNotContain("Failing row");
        }
    }

    @Test
    @DisplayName("한 줄 요약은 바깥 클래스·가장 깊은 원인·SQLState·제약 이름만 담는다")
    void summary() {
        SQLException jdbc = new SQLException(SECRET, "23505");
        ConstraintViolationException hibernate = new ConstraintViolationException(SECRET, jdbc, "insert", "uk_company_name");

        assertThat(RedactedThrowable.summaryOf(new DataIntegrityViolationException(SECRET, hibernate)))
                .isEqualTo(DataIntegrityViolationException.class.getName()
                        + " (rootCause=" + SQLException.class.getName() + ") [sqlState=23505, constraint=uk_company_name]");
    }

    @Test
    @DisplayName("원인이 순환해도 끝난다")
    void cyclicCause() {
        RuntimeException a = new RuntimeException(SECRET);
        RuntimeException b = new RuntimeException(SECRET, a);
        a.initCause(b);

        Throwable redacted = RedactedThrowable.of(a);

        assertThat(redacted.getCause().getCause()).isNull();
        assertThat(RedactedThrowable.summaryOf(a)).doesNotContain("Failing row");
    }

    // --- Postgres: 제약·테이블·컬럼은 오류 문구가 아니라 서버가 보낸 구조화 필드에서 읽는다 ---

    @Test
    @DisplayName("NOT NULL 위반은 Hibernate 가 문구에서 자른 조각 대신 구조화 필드의 테이블·컬럼을 쓴다")
    void postgresNotNullUsesStructuredFields() {
        PSQLException psql = new PSQLException(serverError("23502",
                "null value in column \"email\" of relation \"company\" violates not-null constraint",
                "Failing row contains (7, 홍길동, 010-1234-5678, null).", null, "company", "email"));
        ConstraintViolationException hibernate = new ConstraintViolationException(
                "could not execute statement [" + psql.getMessage() + "]", psql, "insert", "email\" of relation \"company");
        DataIntegrityViolationException spring = new DataIntegrityViolationException(hibernate.getMessage(), hibernate);

        Throwable redacted = RedactedThrowable.of(spring);

        assertThat(redacted.getMessage()).isEqualTo(DataIntegrityViolationException.class.getName());
        assertThat(redacted.getCause().getMessage())
                .isEqualTo(ConstraintViolationException.class.getName() + " [sqlState=23502, table=company, column=email]");
        assertThat(redacted.getCause().getCause().getMessage())
                .isEqualTo(PSQLException.class.getName() + " [sqlState=23502, table=company, column=email]");
        assertThat(RedactedThrowable.summaryOf(spring))
                .isEqualTo(DataIntegrityViolationException.class.getName() + " (rootCause=" + PSQLException.class.getName()
                        + ") [sqlState=23502, table=company, column=email]");
        for (Throwable t = redacted; t != null; t = t.getCause()) {
            assertThat(t.toString()).doesNotContain("홍길동").doesNotContain("010-1234-5678").doesNotContain("of relation");
        }
    }

    @Test
    @DisplayName("서버 문구가 영어가 아니어도(Hibernate 값 null) 구조화 필드로 제약 이름이 남는다")
    void postgresNonEnglishMessageKeepsConstraint() {
        PSQLException psql = new PSQLException(serverError("23505",
                "중복된 키 값이 \"uk_company_business_number\" 고유 제약 조건을 위반함",
                "(business_number)=(123-45-67890) 키가 이미 있습니다.", "uk_company_business_number", "company", null));
        ConstraintViolationException hibernate = new ConstraintViolationException("could not execute statement", psql, "insert", null);

        assertThat(RedactedThrowable.summaryOf(hibernate))
                .isEqualTo(ConstraintViolationException.class.getName() + " (rootCause=" + PSQLException.class.getName()
                        + ") [sqlState=23505, constraint=uk_company_business_number, table=company]")
                .doesNotContain("123-45-67890");
    }

    @Test
    @DisplayName("서버 오류 메시지가 없는 드라이버 예외(연결 실패 등)는 SQLState 만 남긴다")
    void postgresWithoutServerMessage() {
        PSQLException psql = new PSQLException("Connection to db.internal:5432 refused " + SECRET, PSQLState.CONNECTION_UNABLE_TO_CONNECT);

        assertThat(RedactedThrowable.of(psql).getMessage())
                .isEqualTo(PSQLException.class.getName() + " [sqlState=08001]");
    }

    // 백엔드 프로토콜의 ErrorResponse 필드 모양 그대로(필드 타입 문자 + 값, NUL 로 구분).
    private static ServerErrorMessage serverError(String sqlState, String message, String detail,
                                                  String constraint, String table, String column) {
        StringBuilder fields = new StringBuilder("SERROR\0VERROR\0C").append(sqlState).append("\0M").append(message)
                .append("\0D").append(detail).append('\0');
        if (constraint != null) {
            fields.append('n').append(constraint).append('\0');
        }
        if (table != null) {
            fields.append('t').append(table).append('\0');
        }
        if (column != null) {
            fields.append('c').append(column).append('\0');
        }
        return new ServerErrorMessage(fields.toString());
    }
}
