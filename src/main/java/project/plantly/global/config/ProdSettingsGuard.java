package project.plantly.global.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 운영(prod) 프로파일의 부팅 전 점검. 설정이 빠지거나 틀린 채로 뜨면 첫 요청에서야 엉뚱하게 실패하므로
 * (DB 는 접속 오류, 사이트 주소는 로그인이 localhost 로 튐) 컨텍스트를 만들기 전에 한꺼번에 막는다.
 *
 * <p>빈이 아니라 EnvironmentPostProcessor 인 이유: 빈으로 두면 DataSource·JPA 가 먼저 만들어져
 * 이 점검보다 접속 오류가 먼저 터진다. 여기서는 설정 파일과 환경변수를 다 읽은 직후, 빈을 만들기 전에 돈다.
 * 실패 사유는 한 번에 모아 보여 준다 — 하나 고치고 다시 띄우는 일을 반복하지 않게.
 *
 * <p>스키마 관리 설정(ddl-auto=validate, Flyway 켬, baseline-on-migrate 끔, clean 막음)도 여기서 강제하고,
 * ddl-auto 를 건너뛰는 Hibernate 스키마 설정은 아예 쓰지 못하게 한다({@link #checkSchemaOwnership}).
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

    /**
     * 운영에서 설정 자체를 금지하는 Hibernate 스키마 설정의 접두사. Hibernate 6.6 은 이 셋을 다음 순서로 본다:
     * jakarta.* &gt; javax.*(폐기 예정이지만 아직 읽음) &gt; hibernate.hbm2ddl.auto. jakarta·javax 의 database.action 이나
     * scripts.action 이 하나라도 있으면 hbm2ddl.auto(=ddl-auto=validate) 는 아예 읽히지 않는다 — 값이 none 이어도
     * 부팅 시점 검증이 사라진다. 이름 뒤에 ".orm" 을 붙인 설정은 원래 설정보다 먼저 쓰이므로 접두사로 함께 막는다.
     */
    private static final List<String> SCHEMA_TOOLING_PREFIXES = List.of(
            "hibernate.hbm2ddl.auto",
            "jakarta.persistence.schema-generation.",
            "javax.persistence.schema-generation.");

    private final Supplier<Properties> systemProperties;

    public ProdSettingsGuard() {
        this(System::getProperties);
    }

    /** 테스트용: 실제 JVM 시스템 프로퍼티 대신 넣은 값을 본다(다른 테스트의 Hibernate 에 새지 않게). */
    public ProdSettingsGuard(Supplier<Properties> systemProperties) {
        this.systemProperties = systemProperties;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        List<String> active = Arrays.asList(environment.getActiveProfiles());
        if (!active.contains(PROD)) {
            return;
        }
        List<String> problems = check(environment, active, systemProperties.get(), application.getClassLoader());
        if (!problems.isEmpty()) {
            throw new IllegalStateException("운영(prod) 설정이 올바르지 않아 부팅을 중단합니다:\n - "
                    + String.join("\n - ", problems));
        }
    }

    static List<String> check(ConfigurableEnvironment environment, List<String> active,
                              Properties systemProperties, ClassLoader classLoader) {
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

        checkSchemaOwnership(environment, systemProperties, classLoader, problems);
        return problems;
    }

    /**
     * 운영 스키마는 Flyway 만 바꾸고, Hibernate 는 부팅 때 엔티티와 스키마가 맞는지 검증(validate)만 한다.
     * 아래 중 하나라도 어긋나면 Hibernate 나 Flyway 가 운영 DB 를 직접 바꾸거나(update·create, clean),
     * 어긋난 스키마를 받아들이거나(baseline), 부팅 시점 검증이 사라진다(none, 금지 설정). 이 점검은 빈을 만들기 전에
     * 돌므로 DB 연결·Flyway 마이그레이션·Hibernate 스키마 처리보다 먼저 부팅을 막는다.
     *
     * <p>값은 부트가 실제로 쓰는 방식(Binder)으로 읽는다 — 환경변수, SPRING_APPLICATION_JSON, 대괄호 표기
     * (spring.jpa.properties[hibernate.hbm2ddl.auto]), 밑줄·카멜 표기가 부트에 먹히는 그대로 여기서도 보인다.
     * 기본값은 스프링 부트의 기본값과 같게 둔다 — 키가 아예 없을 때 부트가 실제로 쓰는 값으로 판단한다.
     *
     * <p>Hibernate 스키마 설정은 Hibernate 가 읽는 세 곳을 모두 본다: spring.jpa.properties, JVM 시스템 프로퍼티
     * (-D, JAVA_TOOL_OPTIONS — Hibernate 가 Spring 을 거치지 않고 직접 읽는다), 클래스패스의 hibernate.properties.
     */
    private static void checkSchemaOwnership(ConfigurableEnvironment environment, Properties systemProperties,
                                             ClassLoader classLoader, List<String> problems) {
        Binder binder = Binder.get(environment);

        String ddlAuto = binder.bind("spring.jpa.hibernate.ddl-auto", String.class).orElse(null);
        if (ddlAuto == null || !"validate".equalsIgnoreCase(ddlAuto.trim())) {
            problems.add("운영은 spring.jpa.hibernate.ddl-auto=validate 여야 합니다 — 스키마는 Flyway 만 바꾸고 부팅 때 검증합니다 (현재: "
                    + ddlAuto + ", SPRING_JPA_HIBERNATE_DDL_AUTO 확인)");
        }
        requireFlag(binder, "spring.flyway.enabled", true, true, problems);
        requireFlag(binder, "spring.flyway.baseline-on-migrate", false, false, problems);
        requireFlag(binder, "spring.flyway.clean-disabled", true, true, problems);

        Map<String, String> jpaProperties = binder
                .bind("spring.jpa.properties", Bindable.mapOf(String.class, String.class))
                .orElseGet(Map::of);
        jpaProperties.keySet().stream().filter(ProdSettingsGuard::isSchemaTooling).sorted().forEach(key ->
                problems.add("운영은 spring.jpa.properties." + key + " 를 설정할 수 없습니다 — ddl-auto=validate 를 덮거나 끕니다"
                        + " (환경변수·SPRING_APPLICATION_JSON·실행 인자 확인)"));
        systemProperties.stringPropertyNames().stream().filter(ProdSettingsGuard::isSchemaTooling).sorted().forEach(key ->
                problems.add("운영은 JVM 시스템 프로퍼티 " + key + " 를 설정할 수 없습니다 — Hibernate 가 직접 읽어"
                        + " ddl-auto=validate 를 덮거나 끕니다 (-D·JAVA_TOOL_OPTIONS 확인)"));
        if (classLoader != null && classLoader.getResource("hibernate.properties") != null) {
            problems.add("운영 클래스패스에 hibernate.properties 가 있으면 안 됩니다 — Hibernate 가 직접 읽어 스키마 설정이 끼어들 수 있습니다");
        }
    }

    // Hibernate 는 키를 대소문자 그대로 비교하지만, 여기서는 더 넓게(대소문자 무시) 막는다.
    private static boolean isSchemaTooling(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        return SCHEMA_TOOLING_PREFIXES.stream().anyMatch(lower::startsWith);
    }

    private static void requireFlag(Binder binder, String key, boolean bootDefault,
                                    boolean required, List<String> problems) {
        Boolean value;
        try {
            value = binder.bind(key, Boolean.class).orElse(bootDefault);
        } catch (BindException e) {   // "ture" 같은 오타: 부트도 바인딩에서 실패하지만 여기서 이유를 같이 모아 보여 준다
            problems.add("운영은 " + key + "=" + required + " 여야 합니다 (현재 값을 true/false 로 읽을 수 없음)");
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
