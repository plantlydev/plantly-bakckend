package project.plantly.global.logging;

import org.hibernate.JDBCException;
import org.hibernate.exception.ConstraintViolationException;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

// 로그에 넘길 예외에서 메시지만 걷어낸 사본. 스택 프레임과 원인 체인 구조는 그대로 남긴다.
//
// 왜 메시지를 통째로 버리는가: Postgres 제약 위반 메시지는 "Detail: Failing row contains (...)" 로 실패한 행 전체
// (연락처·대표자명·IP 등)를 담고, 예외 객체를 로거에 넘기면 원인 체인을 따라 그 메시지가 찍힌다. 메시지에서
// 위험한 부분만 정규식으로 지우는 방식은 드라이버·방언·라이브러리마다 문구가 달라 새는 경로가 남는다 —
// 그래서 메시지는 하나도 찍지 않고, 원인 추적에 필요한 것(어디서 났는지 = 스택, 무엇이 났는지 = 원래 클래스 이름,
// 어느 제약인지 = SQLState·제약·테이블·컬럼 이름)만 남긴다. 이름들은 스키마 식별자, SQLState 는 표준 코드라 값이 섞이지 않는다.
//
// 제약·테이블·컬럼 이름은 Postgres 가 오류와 함께 보내는 구조화 필드(ServerErrorMessage)에서 읽는다. Hibernate 의
// getConstraintName() 은 영어 오류 문구를 잘라 만든 값이라 서버 lc_messages 가 영어가 아니면 null 이 되고, NOT NULL
// 위반에선 'name" of relation "company' 같은 조각이 된다(2026-11-28 PG15 실측). 구조화 필드가 없을 때(H2 등)만
// Hibernate 값으로 물러선다. ServerErrorMessage 의 getMessage·getDetail·getWhere·getHint 는 값을 담으므로 읽지 않는다.
//
// 로그에는 이렇게 찍힌다:
//   project.plantly.global.logging.RedactedThrowable: org.springframework.dao.DataIntegrityViolationException
//       at ...
//   Caused by: project.plantly.global.logging.RedactedThrowable: org.hibernate.exception.ConstraintViolationException [sqlState=23505, constraint=uk_company_business_number, table=company]
//       at ...
//   Caused by: project.plantly.global.logging.RedactedThrowable: org.postgresql.util.PSQLException [sqlState=23505, constraint=uk_company_business_number, table=company]
//       at ...
//
// suppressed 예외는 옮기지 않는다(대개 자원 정리 실패라 원인 추적에 덜 중요하고, 메시지 경로만 하나 더 늘어난다).
// 원인은 getCause() 로만 따라간다. JDBC 배치 쓰기를 켜면(hibernate.jdbc.batch_size — 지금은 설정 없음) 드라이버 예외가
// BatchUpdateException.getNextException() 쪽에 달릴 수 있어 구조화 필드를 못 찾을 수 있다. logback 도 그 체인은 찍지
// 않으므로 새지는 않고 진단만 빠진다 — 배치를 켤 때 다시 본다.
public final class RedactedThrowable extends RuntimeException {

    // 원인 체인이 비정상적으로 길거나 순환할 때의 상한. 이보다 깊은 원인은 버린다.
    private static final int MAX_CAUSE_DEPTH = 16;

    private RedactedThrowable(String summary, StackTraceElement[] stackTrace, Throwable cause) {
        // suppression 은 끈다(위 주석). 스택은 쓸 수 있게 둬야 setStackTrace 가 먹는다.
        super(summary, cause, false, true);
        setStackTrace(stackTrace);
    }

    // 로거에 예외 대신 넘길 사본.
    public static Throwable of(Throwable e) {
        return redact(e, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    // 스택 없이 한 줄로 남길 때 쓰는 요약 — "원래 클래스 (rootCause=…) [sqlState=…, constraint=…]".
    // 경고 수준 로그(락 경합 등)처럼 스택까지는 필요 없는 곳에 쓴다. DB 정보는 체인 전체에서 찾는다.
    public static String summaryOf(Throwable e) {
        Throwable root = e;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (root.getCause() != null && seen.add(root) && seen.size() < MAX_CAUSE_DEPTH) {
            root = root.getCause();
        }
        String rootCause = (root == e) ? "" : " (rootCause=" + root.getClass().getName() + ")";
        return e.getClass().getName() + rootCause + DbDiagnostics.from(e).format();
    }

    // 생성자에서 스택을 다시 캡처하지 않는다 — 원래 예외의 스택을 옮겨 붙이므로 캡처는 버리는 비용이다.
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }

    private static Throwable redact(Throwable e, int depth, Set<Throwable> seen) {
        if (e == null || depth >= MAX_CAUSE_DEPTH || !seen.add(e)) {
            return null;
        }
        Throwable cause = redact(e.getCause(), depth + 1, seen);
        return new RedactedThrowable(summaryOfSelf(e), e.getStackTrace(), cause);
    }

    // 층마다의 요약. DB 정보는 SQL 층(드라이버·Hibernate 예외)에만 붙인다 — 그 층부터 아래로 찾은 값이다.
    // 스프링 층(DataIntegrityViolationException 등)은 클래스 이름만 둔다. 아래 층에 같은 값이 이미 찍힌다.
    private static String summaryOfSelf(Throwable e) {
        boolean sqlLayer = e instanceof SQLException || e instanceof JDBCException;
        return e.getClass().getName() + (sqlLayer ? DbDiagnostics.from(e).format() : "");
    }

    // 체인에서 찾은 DB 진단 정보. 값이 섞이지 않는 식별자·코드만 담는다.
    private record DbDiagnostics(String sqlState, String constraint, String table, String column) {

        // e 부터 원인 쪽으로 내려가며 찾는다. Postgres 구조화 필드를 가장 먼저 쓰고,
        // 없으면 처음 만나는 SQLState 와 Hibernate 가 뽑은 제약 이름으로 물러선다.
        static DbDiagnostics from(Throwable e) {
            String sqlState = null;
            String hibernateConstraint = null;
            Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Throwable current = e; current != null && seen.add(current) && seen.size() <= MAX_CAUSE_DEPTH;
                 current = current.getCause()) {
                if (current instanceof PSQLException psql && psql.getServerErrorMessage() != null) {
                    ServerErrorMessage server = psql.getServerErrorMessage();
                    return new DbDiagnostics(psql.getSQLState(), server.getConstraint(), server.getTable(), server.getColumn());
                }
                if (sqlState == null) {
                    sqlState = sqlStateOf(current);
                }
                if (hibernateConstraint == null && current instanceof ConstraintViolationException violation) {
                    hibernateConstraint = violation.getConstraintName();
                }
            }
            return new DbDiagnostics(sqlState, hibernateConstraint, null, null);
        }

        private static String sqlStateOf(Throwable e) {
            if (e instanceof SQLException sqlException) {
                return sqlException.getSQLState();
            }
            if (e instanceof JDBCException jdbcException) {
                return jdbcException.getSQLState();
            }
            return null;
        }

        String format() {
            StringBuilder builder = new StringBuilder();
            append(builder, "sqlState", sqlState);
            append(builder, "constraint", constraint);
            append(builder, "table", table);
            append(builder, "column", column);
            return builder.isEmpty() ? "" : " [" + builder + "]";
        }

        private static void append(StringBuilder builder, String key, String value) {
            if (value == null) {
                return;
            }
            if (!builder.isEmpty()) {
                builder.append(", ");
            }
            builder.append(key).append('=').append(value);
        }
    }
}
