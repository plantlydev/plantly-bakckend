package project.plantly.globalTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Spring Security 의 보안 헤더 중 HSTS 만 끈 것을 고정한다(SecurityConfig).
 *
 * <p>HSTS 는 TLS 를 끝내는 Caddy 가 정한다(deploy/Caddyfile). 운영에서는 전달 헤더로 요청이 https 로 보이므로
 * Spring Security 가 켜져 있으면 기본값(max-age 1년 + includeSubDomains)을 따로 붙여 정책이 둘이 되고 헤더가 겹친다.
 * 그래서 https 요청({@code secure(true)})에서 HSTS 가 없어야 하고, 다른 기본 헤더는 그대로 있어야 한다.
 */
@ActiveProfiles("test")
@SpringBootTest
@AutoConfigureMockMvc
@DisplayName("보안 헤더 — HSTS 는 Caddy 가, 나머지는 Spring Security 기본값")
class SecurityHeadersTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    @DisplayName("https 요청에도 Strict-Transport-Security 를 붙이지 않는다")
    void noHstsOnSecureRequest() throws Exception {
        mockMvc.perform(get("/api/v1/meta/options").secure(true))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Strict-Transport-Security"));
    }

    @Test
    @DisplayName("다른 기본 보안 헤더는 그대로 붙인다")
    void otherDefaultHeadersRemain() throws Exception {
        mockMvc.perform(get("/api/v1/meta/options").secure(true))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-XSS-Protection", "0"))
                .andExpect(header().exists("Cache-Control"));
    }
}
