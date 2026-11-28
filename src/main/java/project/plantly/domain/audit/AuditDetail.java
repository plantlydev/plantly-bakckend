package project.plantly.domain.audit;

import project.plantly.domain.auth.social.SocialProvider;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

// 감사 로그의 detail 칸. 아래 팩토리 3개로만 만들 수 있다 — 다른 값(특히 개인정보)이 들어갈 길을 막는다.
//  1. subjectIds: 관리자 회원 목록 조회가 반환한 정보주체 id   예) ids=12,15,40
//  2. deniedRequest: 권한 거절의 메서드 + 경로 패턴(실제 URI 아님) 예) PATCH /api/v1/companies/{id}
//  3. provider: 소셜 로그인 거절의 제공자                      예) provider=NAVER
//
// 길이 상한 MAX_LENGTH 는 컬럼 길이와 같은 값이다(AuditLog). 최악의 경우는 회원 목록 한 페이지(상한 100)의 id 가
// 전부 19자리(Long.MAX_VALUE)일 때로 "ids=" 4 + 1,900 + 쉼표 99 = 2,003자다. 넘으면 DB 오류가 아니라 여기서 실패한다
// (페이지 상한을 올리면 이 예외로 드러난다).
public final class AuditDetail {

    public static final int MAX_LENGTH = 2048;

    private final String value;

    private AuditDetail(String value) {
        if (value.length() > MAX_LENGTH) {
            // 값 자체는 메시지에 넣지 않는다.
            throw new IllegalArgumentException(
                    "감사 detail 이 길이 상한을 넘는다: length=" + value.length() + ", max=" + MAX_LENGTH);
        }
        this.value = value;
    }

    public static AuditDetail subjectIds(List<Long> ids) {
        Objects.requireNonNull(ids, "ids");
        return new AuditDetail(ids.stream()
                .map(id -> String.valueOf(Objects.requireNonNull(id, "id")))
                .collect(Collectors.joining(",", "ids=", "")));
    }

    public static AuditDetail deniedRequest(String method, String pathPattern) {
        return new AuditDetail(requireText(method, "method") + " " + requireText(pathPattern, "pathPattern"));
    }

    public static AuditDetail provider(SocialProvider provider) {
        return new AuditDetail("provider=" + Objects.requireNonNull(provider, "provider").name());
    }

    public String value() {
        return value;
    }

    // 로그·예외 메시지에 정보주체 id 가 섞이지 않게 내용은 찍지 않는다.
    @Override
    public String toString() {
        return "AuditDetail(length=" + value.length() + ")";
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof AuditDetail other && value.equals(other.value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    private static String requireText(String text, String name) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("감사 detail 의 " + name + " 이 비어 있다");
        }
        return text;
    }
}
