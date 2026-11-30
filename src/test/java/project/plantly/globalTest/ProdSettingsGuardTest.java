package project.plantly.globalTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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

    @Test
    @DisplayName("사이트 주소는 https 로 시작하고 끝에 / 가 없어야 한다 (redirect-uri 가 콘솔 등록값과 어긋나지 않게)")
    void baseUrlMustBeHttpsWithoutTrailingSlash() throws IOException {
        assertThatThrownBy(() -> guard.postProcessEnvironment(
                prodEnvironment(with("APP_BASE_URL", "http://beta.plantly.co.kr"), "prod"), new SpringApplication()))
                .hasMessageContaining("https://");
        assertThatThrownBy(() -> guard.postProcessEnvironment(
                prodEnvironment(with("APP_BASE_URL", "https://beta.plantly.co.kr/"), "prod"), new SpringApplication()))
                .hasMessageContaining("끝에 /");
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
