package project.plantly.globalTest;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
}
