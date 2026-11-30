package project.plantly.global.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.util.StringUtils;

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
        if (StringUtils.hasText(baseUrl)) {
            if (!baseUrl.startsWith("https://")) {
                problems.add("APP_BASE_URL 은 https:// 로 시작해야 합니다 (현재: " + baseUrl + ")");
            }
            if (baseUrl.endsWith("/")) {
                // redirect-uri 가 base-url + "/login/oauth2/code/..." 라 // 가 생겨 콘솔 등록값과 어긋난다.
                problems.add("APP_BASE_URL 끝에 / 를 붙이지 마세요 (현재: " + baseUrl + ")");
            }
        }

        if (environment.getProperty("app.nts.fake", Boolean.class, false)) {
            problems.add("운영에서 가짜 국세청 클라이언트를 쓸 수 없습니다 (NTS_FAKE 를 빼거나 false 로)");
        }
        if (environment.getProperty("app.auth.local-login-enabled", Boolean.class, false)) {
            problems.add("운영은 소셜 로그인 전용입니다. app.auth.local-login-enabled 를 켤 수 없습니다");
        }
        return problems;
    }

    // 설정 파일 처리(ConfigDataEnvironmentPostProcessor)가 끝난 뒤에 돌아야 prod 프로파일과 그 값이 보인다.
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    private record Required(String key, String env) {
    }
}
