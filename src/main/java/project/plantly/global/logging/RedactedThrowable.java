package project.plantly.global.logging;

import org.hibernate.JDBCException;
import org.hibernate.exception.ConstraintViolationException;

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
// 어느 제약인지 = SQLState·제약 이름)만 남긴다. 제약 이름·SQLState 는 스키마 식별자·표준 코드라 값이 섞이지 않는다.
//
// 로그에는 이렇게 찍힌다:
//   project.plantly.global.logging.RedactedThrowable: org.springframework.dao.DataIntegrityViolationException
//       at ...
//   Caused by: project.plantly.global.logging.RedactedThrowable: org.hibernate.exception.ConstraintViolationException [sqlState=23505, constraint=uk_company_business_number]
//       at ...
//
// suppressed 예외는 옮기지 않는다(대개 자원 정리 실패라 원인 추적에 덜 중요하고, 메시지 경로만 하나 더 늘어난다).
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

    // 스택 없이 한 줄로 남길 때 쓰는 요약 — "원래 클래스 [sqlState=…, constraint=…]" 를 가장 깊은 원인 기준으로.
    // 경고 수준 로그(락 경합 등)처럼 스택까지는 필요 없는 곳에 쓴다.
    public static String summaryOf(Throwable e) {
        Throwable root = e;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (root.getCause() != null && seen.add(root) && seen.size() < MAX_CAUSE_DEPTH) {
            root = root.getCause();
        }
        String sqlState = sqlStateIn(e);
        String constraint = constraintIn(e);
        String rootCause = (root == e) ? "" : " (rootCause=" + root.getClass().getName() + ")";
        return e.getClass().getName() + rootCause + details(sqlState, constraint);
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

    private static String summaryOfSelf(Throwable e) {
        String sqlState = null;
        String constraint = null;
        if (e instanceof SQLException sqlException) {
            sqlState = sqlException.getSQLState();
        }
        if (e instanceof JDBCException jdbcException) {
            sqlState = jdbcException.getSQLState();
        }
        if (e instanceof ConstraintViolationException violation) {
            constraint = violation.getConstraintName();
        }
        return e.getClass().getName() + details(sqlState, constraint);
    }

    // 원인 체인에서 처음 만나는 SQLState.
    private static String sqlStateIn(Throwable e) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = e; current != null && seen.add(current) && seen.size() <= MAX_CAUSE_DEPTH;
             current = current.getCause()) {
            if (current instanceof SQLException sqlException && sqlException.getSQLState() != null) {
                return sqlException.getSQLState();
            }
            if (current instanceof JDBCException jdbcException && jdbcException.getSQLState() != null) {
                return jdbcException.getSQLState();
            }
        }
        return null;
    }

    // 원인 체인에서 처음 만나는 제약 이름. Hibernate 방언이 DB 메시지에서 꺼내 둔 값이다.
    private static String constraintIn(Throwable e) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = e; current != null && seen.add(current) && seen.size() <= MAX_CAUSE_DEPTH;
             current = current.getCause()) {
            if (current instanceof ConstraintViolationException violation && violation.getConstraintName() != null) {
                return violation.getConstraintName();
            }
        }
        return null;
    }

    private static String details(String sqlState, String constraint) {
        if (sqlState == null && constraint == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder(" [");
        if (sqlState != null) {
            builder.append("sqlState=").append(sqlState);
        }
        if (constraint != null) {
            if (sqlState != null) {
                builder.append(", ");
            }
            builder.append("constraint=").append(constraint);
        }
        return builder.append(']').toString();
    }
}
