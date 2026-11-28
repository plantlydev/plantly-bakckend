package project.plantly.globalTest;

import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import project.plantly.companyTest.support.PostgresContainerTest;
import project.plantly.global.logging.RedactedThrowable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

// 실제 Postgres 에서 제약 위반 4종이 로그용 요약에 어떻게 남는가 — 구조화 필드(ServerErrorMessage)에서 읽은
// 제약·테이블·컬럼은 남고, 오류 메시지의 값(Detail: Key (...)=(...), Failing row contains (...))은 남지 않는다.
// Hibernate 를 거치게(EntityManager) 해서 실제 앱의 예외 체인(Hibernate 예외 → PSQLException)과 같게 둔다.
// 표는 이 테스트 전용이고 끝나면 지운다(싱글톤 컨테이너를 다른 테스트와 같이 쓴다).
@DisplayName("Postgres 오류 로그 - 구조화 필드로 제약 위치를 남기고 값은 남기지 않는다")
class PostgresErrorLogRedactionTest extends PostgresContainerTest {

    private static final String NAME = "홍길동";
    private static final String EMAIL = "hong@secret.kr";

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void createTables() {
        dropTables();
        jdbcTemplate.execute("create table redaction_probe_parent (id int primary key)");
        jdbcTemplate.execute("create table redaction_probe (id int primary key, name text not null,"
                + " email text constraint uk_redaction_probe_email unique,"
                + " age int constraint ck_redaction_probe_age check (age > 0),"
                + " parent_id int constraint fk_redaction_probe_parent references redaction_probe_parent (id))");
        jdbcTemplate.update("insert into redaction_probe (id, name, email) values (1, ?, ?)", NAME, EMAIL);
    }

    @AfterEach
    void dropTables() {
        jdbcTemplate.execute("drop table if exists redaction_probe");
        jdbcTemplate.execute("drop table if exists redaction_probe_parent");
    }

    @Test
    @DisplayName("유니크 위반: 제약·테이블 이름")
    void unique() {
        assertRedacted(violation("insert into redaction_probe (id, name, email) values (2, '" + NAME + "', '" + EMAIL + "')"),
                "[sqlState=23505, constraint=uk_redaction_probe_email, table=redaction_probe]");
    }

    @Test
    @DisplayName("NOT NULL 위반: 제약 이름 대신 테이블·컬럼 이름(Hibernate 의 문구 조각이 아니다)")
    void notNull() {
        assertRedacted(violation("insert into redaction_probe (id, name, email) values (3, null, 'other-" + EMAIL + "')"),
                "[sqlState=23502, table=redaction_probe, column=name]");
    }

    @Test
    @DisplayName("CHECK 위반: 제약·테이블 이름")
    void check() {
        assertRedacted(violation("insert into redaction_probe (id, name, email, age) values (4, '" + NAME + "', 'c-" + EMAIL + "', -5)"),
                "[sqlState=23514, constraint=ck_redaction_probe_age, table=redaction_probe]");
    }

    @Test
    @DisplayName("FK 위반: 제약·테이블 이름")
    void foreignKey() {
        assertRedacted(violation("insert into redaction_probe (id, name, email, parent_id) values (5, '" + NAME + "', 'f-" + EMAIL + "', 999)"),
                "[sqlState=23503, constraint=fk_redaction_probe_parent, table=redaction_probe]");
    }

    private Throwable violation(String sql) {
        Throwable thrown = catchThrowable(() ->
                transactionTemplate.executeWithoutResult(status -> entityManager.createNativeQuery(sql).executeUpdate()));
        assertThat(thrown).as("제약 위반이 나야 한다").isNotNull();
        return thrown;
    }

    private static void assertRedacted(Throwable thrown, String expectedDetails) {
        assertThat(RedactedThrowable.summaryOf(thrown)).endsWith(expectedDetails);

        Throwable redacted = RedactedThrowable.of(thrown);
        assertThat(redacted.getCause()).as("Hibernate → 드라이버 층이 남는다").isNotNull();
        for (Throwable t = redacted; t != null; t = t.getCause()) {
            assertThat(t.toString())
                    .doesNotContain(NAME)
                    .doesNotContain(EMAIL)
                    .doesNotContain("Failing row")
                    .doesNotContain("Key (")
                    .doesNotContain("of relation");
        }
        // 드라이버 층(가장 깊은 곳)에 같은 정보가 붙는다.
        Throwable driver = redacted;
        while (driver.getCause() != null) {
            driver = driver.getCause();
        }
        assertThat(driver.getMessage()).isEqualTo("org.postgresql.util.PSQLException " + expectedDetails);
    }
}
