package project.plantly.globalTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;
import project.plantly.global.config.ProdSettingsGuard;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// ProdSettingsGuard: 실제 application.properties + application-prod.properties 를 읽고, 그 위에 환경변수 자리를 얹어
// 운영 부팅 전 점검이 설정 파일과 맞물리는지 본다. (설정 파일 키 이름이 바뀌면 여기서 깨진다)
class ProdSettingsGuardTest {

    private static final Map<String, Object> COMPLETE_ENV = Map.of(
            "DB_URL", "jdbc:postgresql://db.internal:5432/plantly",
            "DB_USERNAME", "plantly_app",
            "DB_PASSWORD", "secret",
            "APP_BASE_URL", "https://beta.plantly.co.kr");

    private final ProdSettingsGuard guard = new ProdSettingsGuard();

    @Test
    @DisplayName("필수 환경변수가 다 있으면 통과하고, 운영 파일의 값(쿠키 secure·SQL 로그 끔·CORS=사이트 주소)이 적용된다")
    void completeProdSettingsPass() throws IOException {
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");

        assertThatCode(() -> guard.postProcessEnvironment(environment, new SpringApplication())).doesNotThrowAnyException();
        assertThat(environment.getProperty("server.servlet.session.cookie.secure")).isEqualTo("true");
        assertThat(environment.getProperty("spring.jpa.properties.hibernate.show_sql")).isEqualTo("false");
        assertThat(environment.getProperty("logging.level.org.hibernate.orm.jdbc.bind")).isEqualTo("OFF");
        assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("none");
        assertThat(environment.getProperty("app.cors.allowed-origins")).isEqualTo("https://beta.plantly.co.kr");
    }

    @Test
    @DisplayName("환경변수가 하나도 없으면 빠진 이름을 한 번에 전부 알려 주며 부팅을 막는다")
    void missingEnvListsEveryName() throws IOException {
        StandardEnvironment environment = prodEnvironment(Map.of(), "prod");

        assertThatThrownBy(() -> guard.postProcessEnvironment(environment, new SpringApplication()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DB_URL")
                .hasMessageContaining("DB_USERNAME")
                .hasMessageContaining("DB_PASSWORD")
                .hasMessageContaining("APP_BASE_URL");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "https://beta.plantly.co.kr",
            "https://plantly.co.kr",
            "https://beta.plantly.co.kr:8443",
    })
    @DisplayName("사이트 주소는 https://호스트[:포트] 형식만 통과한다")
    void originFormIsAccepted(String baseUrl) {
        assertThatCode(() -> guard.postProcessEnvironment(
                prodEnvironment(with("APP_BASE_URL", baseUrl), "prod"), new SpringApplication()))
                .doesNotThrowAnyException();
    }

    // redirect-uri 는 이 값 + "/login/oauth2/code/..." 다. 경로·슬래시가 있으면 콘솔 등록값과 어긋나고,
    // 쿼리·프래그먼트가 있으면 붙인 경로가 그 안으로 들어간다. 사용자 정보 주소는 실제 호스트를 속인다.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "http://beta.plantly.co.kr",                 // https 아님
            "beta.plantly.co.kr",                        // 스킴 없음
            "https:beta.plantly.co.kr",                  // 호스트 없는 불투명 URI
            "https://beta.plantly.co.kr/",               // 끝 슬래시
            "https://beta.plantly.co.kr/app",            // 경로
            "https://beta.plantly.co.kr/app/",           // 경로 + 끝 슬래시
            "https://beta.plantly.co.kr?ref=naver",      // 쿼리
            "https://beta.plantly.co.kr/app?ref=naver",  // 경로 + 쿼리
            "https://beta.plantly.co.kr?",               // 빈 쿼리 구분자
            "https://beta.plantly.co.kr#top",            // 프래그먼트
            "https://beta.plantly.co.kr#",               // 빈 프래그먼트 구분자
            "https://user:pw@beta.plantly.co.kr",        // 사용자 정보
            "https://beta.plantly.co.kr@evil.example",   // 사용자 정보로 호스트 속이기
            "https://beta.plantly.co.kr:",               // 빈 포트
            "https://beta.plantly.co.kr:99999",          // 범위 밖 포트
            "https://beta.plantly.co.kr\n",              // 환경변수 끝 개행
            " https://beta.plantly.co.kr",               // 앞 공백
    })
    @DisplayName("사이트 주소에 경로·끝 슬래시·쿼리·프래그먼트·사용자 정보가 있거나 https 가 아니면 부팅을 막는다")
    void nonOriginIsRejected(String baseUrl) {
        assertThatThrownBy(() -> guard.postProcessEnvironment(
                prodEnvironment(with("APP_BASE_URL", baseUrl), "prod"), new SpringApplication()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("https://호스트[:포트]");
    }

    @Test
    @DisplayName("운영에서 가짜 국세청·자체 로그인은 켤 수 없다")
    void fakeNtsAndLocalLoginAreRejected() throws IOException {
        Map<String, Object> env = with("NTS_FAKE", "true");
        StandardEnvironment environment = prodEnvironment(env, "prod");
        environment.getPropertySources().addFirst(new MapPropertySource("override",
                Map.of("app.auth.local-login-enabled", "true")));

        assertThatThrownBy(() -> guard.postProcessEnvironment(environment, new SpringApplication()))
                .hasMessageContaining("국세청")
                .hasMessageContaining("local-login-enabled");
    }

    @Test
    @DisplayName("prod 와 seed·local·test 를 같이 켜면 막는다 (운영 DB 에 가짜 데이터가 들어가는 사고)")
    void prodWithSeedIsRejected() throws IOException {
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod", "seed");

        assertThatThrownBy(() -> guard.postProcessEnvironment(environment, new SpringApplication()))
                .hasMessageContaining("'seed'");
    }

    @Test
    @DisplayName("prod 가 아니면 아무것도 보지 않는다 (로컬·테스트 부팅에 영향 없음)")
    void nonProdIsIgnored() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles("local");

        assertThatCode(() -> guard.postProcessEnvironment(environment, new SpringApplication())).doesNotThrowAnyException();
    }

    private static Map<String, Object> with(String key, String value) {
        Map<String, Object> env = new HashMap<>(COMPLETE_ENV);
        env.put(key, value);
        return env;
    }

    // 우선순위는 실제 부팅과 같다: 환경변수 > application-prod > application.
    private static StandardEnvironment prodEnvironment(Map<String, Object> env, String... profiles) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addLast(new MapPropertySource("env", env));
        environment.getPropertySources().addLast(new ResourcePropertySource(new ClassPathResource("application-prod.properties")));
        environment.getPropertySources().addLast(new ResourcePropertySource(new ClassPathResource("application.properties")));
        environment.setActiveProfiles(profiles);
        return environment;
    }
}
