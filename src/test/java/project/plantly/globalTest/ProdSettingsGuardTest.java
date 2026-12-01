package project.plantly.globalTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.SpringApplicationJsonEnvironmentPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.support.ResourcePropertySource;
import project.plantly.global.config.ProdSettingsGuard;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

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
        assertThat(environment.getProperty("app.cors.allowed-origins")).isEqualTo("https://beta.plantly.co.kr");
        // 스키마는 Flyway 만 바꾼다
        assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
        assertThat(environment.getProperty("spring.flyway.enabled")).isEqualTo("true");
        assertThat(environment.getProperty("spring.flyway.baseline-on-migrate")).isEqualTo("false");
        assertThat(environment.getProperty("spring.flyway.clean-disabled")).isEqualTo("true");
    }

    // 운영 파일은 맞아도, 배포 환경변수 하나로 Hibernate·Flyway 가 운영 DB 를 직접 바꾸는 쪽으로 뒤집힐 수 있다.
    // 실제 부팅처럼 OS 환경변수 형태(SPRING_JPA_HIBERNATE_DDL_AUTO 등)로 얹어 확인한다.
    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
            "SPRING_JPA_HIBERNATE_DDL_AUTO, update,  spring.jpa.hibernate.ddl-auto=validate",
            "SPRING_JPA_HIBERNATE_DDL_AUTO, create,  spring.jpa.hibernate.ddl-auto=validate",
            "SPRING_JPA_HIBERNATE_DDL_AUTO, none,    spring.jpa.hibernate.ddl-auto=validate",
            "SPRING_FLYWAY_ENABLED,             false, spring.flyway.enabled=true",
            "SPRING_FLYWAY_BASELINE_ON_MIGRATE, true,  spring.flyway.baseline-on-migrate=false",
            "SPRING_FLYWAY_CLEAN_DISABLED,      false, spring.flyway.clean-disabled=true",
            "SPRING_FLYWAY_CLEAN_DISABLED,      ture,  spring.flyway.clean-disabled=true",
    })
    @DisplayName("스키마 관리 설정이 환경변수로 뒤집히면 부팅을 막는다")
    void schemaOwnershipOverrideIsRejected(String envName, String value, String expected) throws IOException {
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(envName, value)));

        assertThatThrownBy(() -> guard.postProcessEnvironment(environment, new SpringApplication()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(expected);
    }

    // 부트의 완화 바인딩(밑줄·카멜 표기)도 ddl-auto 로 먹히므로 같은 키로 본다.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "--spring.jpa.hibernate.ddl_auto=update",
            "--spring.jpa.hibernate.ddlAuto=update",
    })
    @DisplayName("ddl-auto 를 다른 표기로 바꿔도 부팅을 막는다")
    void ddlAutoRelaxedFormIsRejected(String arg) throws IOException {
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");
        environment.getPropertySources().addFirst(new SimpleCommandLinePropertySource(arg));

        assertThatThrownBy(() -> guard.postProcessEnvironment(environment, new SpringApplication()))
                .hasMessageContaining("spring.jpa.hibernate.ddl-auto=validate");
    }

    // ddl-auto 를 건너뛰는 Hibernate 스키마 설정은 값과 상관없이 설정 자체를 막는다.
    // jakarta·javax 설정이 있으면 Hibernate 는 hbm2ddl.auto(=validate)를 읽지 않고, ".orm" 을 붙인 설정은 원래 설정보다 먼저 쓴다.
    @ParameterizedTest(name = "env {0}={1}")
    @CsvSource({
            "SPRING_JPA_PROPERTIES_HIBERNATE_HBM2DDL_AUTO,     update,   'spring.jpa.properties.hibernate.hbm2ddl.auto '",
            "SPRING_JPA_PROPERTIES_HIBERNATE_HBM2DDL_AUTO,     validate, 'spring.jpa.properties.hibernate.hbm2ddl.auto '",
            "SPRING_JPA_PROPERTIES_HIBERNATE_HBM2DDL_AUTO,     none,     'spring.jpa.properties.hibernate.hbm2ddl.auto '",
            "SPRING_JPA_PROPERTIES_HIBERNATE_HBM2DDL_AUTO_ORM, update,   'spring.jpa.properties.hibernate.hbm2ddl.auto.orm '",
    })
    @DisplayName("Hibernate 스키마 설정을 환경변수로 넣으면 값과 상관없이 부팅을 막는다")
    void schemaToolingEnvIsRejected(String envName, String value, String expected) throws IOException {
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(envName, value)));

        assertThatThrownBy(() -> guard.postProcessEnvironment(environment, new SpringApplication()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(expected);
    }

    // 하이픈이 든 jakarta·javax 키는 일반 환경변수로는 못 만들지만 실행 인자·설정 파일로는 들어온다. 대괄호 표기도 같은 키로 묶인다.
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "--spring.jpa.properties.jakarta.persistence.schema-generation.database.action=create     | 'spring.jpa.properties.jakarta.persistence.schema-generation.database.action '",
            "--spring.jpa.properties.jakarta.persistence.schema-generation.database.action=none       | 'spring.jpa.properties.jakarta.persistence.schema-generation.database.action '",
            "--spring.jpa.properties.jakarta.persistence.schema-generation.database.action.orm=create | 'spring.jpa.properties.jakarta.persistence.schema-generation.database.action.orm '",
            "--spring.jpa.properties.jakarta.persistence.schema-generation.scripts.action=create      | 'spring.jpa.properties.jakarta.persistence.schema-generation.scripts.action '",
            "--spring.jpa.properties.javax.persistence.schema-generation.database.action=create       | 'spring.jpa.properties.javax.persistence.schema-generation.database.action '",
            "--spring.jpa.properties.javax.persistence.schema-generation.scripts.action=create        | 'spring.jpa.properties.javax.persistence.schema-generation.scripts.action '",
            "--spring.jpa.properties[hibernate.hbm2ddl.auto]=update                                   | 'spring.jpa.properties.hibernate.hbm2ddl.auto '",
            "--spring.jpa.properties[hibernate.hbm2ddl.auto.orm]=update                               | 'spring.jpa.properties.hibernate.hbm2ddl.auto.orm '",
    })
    @DisplayName("Hibernate 스키마 설정을 실행 인자(대괄호 표기 포함)로 넣으면 값과 상관없이 부팅을 막는다")
    void schemaToolingArgIsRejected(String arg, String expected) throws IOException {
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");
        environment.getPropertySources().addFirst(new SimpleCommandLinePropertySource(arg));

        assertThatThrownBy(() -> guard.postProcessEnvironment(environment, new SpringApplication()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(expected);
    }

    @Test
    @DisplayName("SPRING_APPLICATION_JSON 으로 넣은 jakarta 스키마 설정도 막는다 (환경변수로 하이픈 키를 넣는 길)")
    void schemaToolingViaSpringApplicationJsonIsRejected() throws IOException {
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of("SPRING_APPLICATION_JSON",
                "{\"spring.jpa.properties.jakarta.persistence.schema-generation.database.action\":\"create\"}")));
        SpringApplication application = new SpringApplication();
        new SpringApplicationJsonEnvironmentPostProcessor().postProcessEnvironment(environment, application);

        assertThatThrownBy(() -> guard.postProcessEnvironment(environment, application))
                .hasMessageContaining("spring.jpa.properties.jakarta.persistence.schema-generation.database.action ");
    }

    // Hibernate 는 JVM 시스템 프로퍼티를 Spring 을 거치지 않고 직접 읽는다(-D, JAVA_TOOL_OPTIONS).
    // 실제 System 프로퍼티를 건드리면 같은 JVM 의 다른 테스트 Hibernate 에 새므로 대신 넣는다.
    @ParameterizedTest(name = "-D{0}={1}")
    @CsvSource({
            "jakarta.persistence.schema-generation.database.action, create",
            "javax.persistence.schema-generation.database.action,   create",
            "jakarta.persistence.schema-generation.scripts.action,  create",
            "hibernate.hbm2ddl.auto.orm,                            update",
            "hibernate.hbm2ddl.auto,                                update",
    })
    @DisplayName("Hibernate 스키마 설정을 JVM 시스템 프로퍼티로 넣으면 부팅을 막는다")
    void schemaToolingSystemPropertyIsRejected(String key, String value) throws IOException {
        Properties system = new Properties();
        system.setProperty(key, value);
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");

        assertThatThrownBy(() -> new ProdSettingsGuard(() -> system).postProcessEnvironment(environment, new SpringApplication()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JVM 시스템 프로퍼티 " + key + " ");
    }

    @Test
    @DisplayName("스키마와 무관한 시스템 프로퍼티·Hibernate 설정은 통과한다")
    void unrelatedSettingsPass() throws IOException {
        Properties system = new Properties();
        system.setProperty("user.timezone", "Asia/Seoul");
        system.setProperty("hibernate.jdbc.time_zone", "UTC");
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");
        environment.getPropertySources().addFirst(new SimpleCommandLinePropertySource(
                "--spring.jpa.properties.hibernate.default_batch_fetch_size=100"));

        assertThatCode(() -> new ProdSettingsGuard(() -> system).postProcessEnvironment(environment, new SpringApplication()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("클래스패스에 hibernate.properties 가 있으면 부팅을 막는다 (Hibernate 가 직접 읽는 파일)")
    void hibernatePropertiesOnClasspathIsRejected(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("hibernate.properties"), "hibernate.hbm2ddl.auto=update\n");
        SpringApplication application = new SpringApplication();
        application.setResourceLoader(new DefaultResourceLoader(new URLClassLoader(new URL[]{dir.toUri().toURL()}, null)));

        assertThatThrownBy(() -> guard.postProcessEnvironment(prodEnvironment(COMPLETE_ENV, "prod"), application))
                .hasMessageContaining("hibernate.properties");
    }

    @Test
    @DisplayName("ddl-auto 값의 대소문자·앞뒤 공백은 같은 값으로 본다 (Hibernate 와 같은 해석)")
    void ddlAutoValidateIgnoresCaseAndSpaces() throws IOException {
        StandardEnvironment environment = prodEnvironment(COMPLETE_ENV, "prod");
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                Map.of("SPRING_JPA_HIBERNATE_DDL_AUTO", " VALIDATE ")));

        assertThatCode(() -> guard.postProcessEnvironment(environment, new SpringApplication())).doesNotThrowAnyException();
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
    // OS 환경변수를 얹는 테스트는 실제 부팅과 같은 이름(systemEnvironment)을 쓴다 — 부트는 이 이름일 때만
    // SPRING_JPA_PROPERTIES_X_Y 를 spring.jpa.properties 맵 키로 풀어 준다.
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
