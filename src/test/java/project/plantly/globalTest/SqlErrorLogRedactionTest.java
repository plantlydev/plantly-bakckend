package project.plantly.globalTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import project.plantly.domain.auth.social.SocialAccount;
import project.plantly.domain.auth.social.SocialProvider;
import project.plantly.domain.auth.social.repository.SocialAccountRepository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Hibernate(SqlExceptionHelper)는 SQL 오류를 만나면 예외를 던지기 전에 DB 메시지 원문을 직접 ERROR 로 찍는다.
// 제약 위반 메시지에는 위반한 값이 들어 있으므로(H2 는 키 값, Postgres 는 "Failing row contains" 로 행 전체)
// 전역 핸들러를 고쳐도 이 경로로 샌다. application.properties 에서 그 로거를 끈 상태를 잠가 둔다.
@DataJpaTest
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("SQL 오류 로그 - Hibernate 가 DB 메시지 원문을 찍지 않는다")
class SqlErrorLogRedactionTest {

    private static final String SECRET_VALUE = "secret-provider-id-4821";

    @Autowired
    private SocialAccountRepository socialAccountRepository;

    @Test
    @DisplayName("유니크 제약 위반의 값이 로그에 남지 않는다")
    void constraintViolationValueIsNotLogged(CapturedOutput output) {
        socialAccountRepository.saveAndFlush(SocialAccount.link(1L, SocialProvider.NAVER, SECRET_VALUE, null));

        assertThatThrownBy(() -> socialAccountRepository.saveAndFlush(
                SocialAccount.link(2L, SocialProvider.NAVER, SECRET_VALUE, null)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(SECRET_VALUE);  // 예외 메시지에는 실제로 값이 들어 있다 — 로그로만 안 나가야 한다

        assertThat(output.getAll()).doesNotContainIgnoringCase(SECRET_VALUE);
    }
}
