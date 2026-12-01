package project.plantly.global.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * 운영(prod) 프로파일의 부팅 전 점검. 설정이 빠지거나 틀린 채로 뜨면 첫 요청에서야 엉뚱하게 실패하므로
 * (DB 는 접속 오류, 사이트 주소는 로그인이 localhost 로 튐) 컨텍스트를 만들기 전에 한꺼번에 막는다.
 *
 * <p>빈이 아니라 EnvironmentPostProcessor 인 이유: 빈으로 두면 DataSource·JPA 가 먼저 만들어져
 * 이 점검보다 접속 오류가 먼저 터진다. 여기서는 설정 파일과 환경변수를 다 읽은 직후, 빈을 만들기 전에 돈다.
 * 실패 사유는 한 번에 모아 보여 준다 — 하나 고치고 다시 띄우는 일을 반복하지 않게.
 *
 * <p>스키마 관리 설정(ddl-auto=validate, Flyway 켬, baseline-on-migrate 끔, clean 막음)도 여기서 강제한다.
 * 빈을 만들기 전이라 Flyway 마이그레이션이나 Hibernate 의 스키마 처리가 DB 에 닿기 전에 막힌다.
 *
 * <p>여기서 보지 않는 비밀값: 소셜 키(OAuth2ClientConfig·부트), 국세청 키(NtsConfig), 재가입 키(RejoinProperties)는
 * 프로파일과 무관하게 이미 부팅을 막는다.
 */
public class ProdSettingsGuard implements EnvironmentPostProcessor, Ordered {

    static final String PROD = "prod";

    /** 운영 프로파일에서 비어 있으면 안 되는 설정과, 비었을 때 넣어야 할 환경변수. */
    private static final List<Required> REQUIRED = List.of(
            new Required("spring.datasource.url", "DB_URL"),
            new Required("spring.datasource.username", "DB_USERNAME"),
            new Required("spring.datasource.password", "DB_PASSWORD"),
            new Required("app.frontend.base-url", "APP_BASE_URL"));

    /** 운영과 같이 켜지면 안 되는 프로파일. seed 는 가짜 회사·계정을 넣고, local·test 는 가짜 국세청·자체 로그인을 켠다. */
    private static final Set<String> FORBIDDEN_WITH_PROD = Set.of("local", "test", "seed");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        List<String> active = Arrays.asList(environment.getActiveProfiles());
        if (!active.contains(PROD)) {
            return;
        }
        List<String> problems = check(environment, active);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("운영(prod) 설정이 올바르지 않아 부팅을 중단합니다:\n - "
                    + String.join("\n - ", problems));
        }
    }

    static List<String> check(ConfigurableEnvironment environment, List<String> active) {
        List<String> problems = new ArrayList<>();

        active.stream().filter(FORBIDDEN_WITH_PROD::contains).forEach(profile ->
                problems.add("prod 와 '" + profile + "' 프로파일을 같이 켤 수 없습니다 (SPRING_PROFILES_ACTIVE 확인)"));

        for (Required required : REQUIRED) {
            if (!StringUtils.hasText(environment.getProperty(required.key()))) {
                problems.add(required.key() + " 가 비어 있습니다. 환경변수 " + required.env() + " 를 넣으세요");
            }
        }

        String baseUrl = environment.getProperty("app.frontend.base-url");
        if (StringUtils.hasText(baseUrl) && !isOrigin(baseUrl)) {
            problems.add("APP_BASE_URL 은 https://호스트[:포트] 형식이어야 합니다 — 경로·끝 슬래시·쿼리·프래그먼트·사용자 정보 불가 (현재: "
                    + baseUrl + ")");
        }

        if (environment.getProperty("app.nts.fake", Boolean.class, false)) {
            problems.add("운영에서 가짜 국세청 클라이언트를 쓸 수 없습니다 (NTS_FAKE 를 빼거나 false 로)");
        }
        if (environment.getProperty("app.auth.local-login-enabled", Boolean.class, false)) {
            problems.add("운영은 소셜 로그인 전용입니다. app.auth.local-login-enabled 를 켤 수 없습니다");
        }

        checkSchemaOwnership(environment, problems);
        return problems;
    }

    /**
     * 운영 스키마는 Flyway 만 바꾼다. 아래 넷 중 하나라도 어긋나면 Hibernate 나 Flyway 가 운영 DB 를 직접 바꾸거나
     * (update·create, clean) 어긋난 스키마를 받아들인 채(baseline) 뜬다. 이 점검은 빈을 만들기 전에 돌므로
     * Flyway 마이그레이션·Hibernate 스키마 처리보다 먼저 부팅을 막는다.
     * 기본값은 스프링 부트의 기본값과 같게 둔다 — 키가 아예 없을 때 부트가 실제로 쓰는 값으로 판단한다.
     */
    private static void checkSchemaOwnership(ConfigurableEnvironment environment, List<String> problems) {
        String ddlAuto = environment.getProperty("spring.jpa.hibernate.ddl-auto");
        if (ddlAuto == null || !"validate".equalsIgnoreCase(ddlAuto.trim())) {
            problems.add("운영은 spring.jpa.hibernate.ddl-auto=validate 여야 합니다 — 스키마는 Flyway 만 바꿉니다 (현재: "
                    + ddlAuto + ", SPRING_JPA_HIBERNATE_DDL_AUTO 확인)");
        }
        requireFlag(environment, "spring.flyway.enabled", true, true, problems);
        requireFlag(environment, "spring.flyway.baseline-on-migrate", false, false, problems);
        requireFlag(environment, "spring.flyway.clean-disabled", true, true, problems);
    }

    private static void requireFlag(ConfigurableEnvironment environment, String key, boolean bootDefault,
                                    boolean required, List<String> problems) {
        Boolean value;
        try {
            value = environment.getProperty(key, Boolean.class, bootDefault);
        } catch (RuntimeException e) {   // "ture" 같은 오타: 부트도 바인딩에서 실패하지만 여기서 이유를 같이 모아 보여 준다
            problems.add("운영은 " + key + "=" + required + " 여야 합니다 (현재 값을 true/false 로 읽을 수 없음: "
                    + environment.getProperty(key) + ")");
            return;
        }
        if (value != required) {
            problems.add("운영은 " + key + "=" + required + " 여야 합니다 (현재: " + value + ")");
        }
    }

    /**
     * 사이트 주소가 출처(origin) 하나인지 본다: {@code https://호스트} 또는 {@code https://호스트:포트}.
     * 이 값 뒤에 "/login/oauth2/code/..." 를 붙여 redirect-uri 를 만들고 로그인 후 이동 주소로도 쓰므로,
     * 경로·끝 슬래시가 있으면 콘솔 등록값과 어긋나고, 쿼리·프래그먼트가 있으면 붙인 경로가 그 안으로 들어가 버린다.
     * 문자열 접두사가 아니라 URI 로 파싱해서 본다 — "https://a.com@evil.com" 같은 사용자 정보 주소도 걸러진다.
     */
    static boolean isOrigin(String value) {
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            return false;   // 공백·줄바꿈이 섞인 값도 여기서 걸린다(환경변수 끝의 개행 등)
        }
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null) {
            return false;   // http, "https:host" 같은 불투명 URI, 호스트 없는 주소
        }
        int port = uri.getPort();
        if (port == 0 || port > 65535) {
            return false;
        }
        // 호스트와 포트만으로 다시 조립한 주소와 글자 그대로 같아야 한다. 경로("/" 포함)·쿼리·프래그먼트·사용자 정보는
        // 물론, 빈 구분자만 남은 "https://host?", "https://host#", "https://host:" 도 여기서 어긋나 걸린다.
        String origin = "https://" + uri.getHost() + (port == -1 ? "" : ":" + port);
        return value.equals(origin);
    }

    // 설정 파일 처리(ConfigDataEnvironmentPostProcessor)가 끝난 뒤에 돌아야 prod 프로파일과 그 값이 보인다.
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    private record Required(String key, String env) {
    }
}
