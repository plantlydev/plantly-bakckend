package project.plantly.globalTest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import java.io.IOException;
import java.util.Properties;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 운영 프로파일의 클라이언트 IP 설정(application-prod.properties 의 forward-headers 블록)을 고정한다.
 *
 * <p>internal-proxies 는 Tomcat RemoteIpValve 가 X-Forwarded-For 를 믿을 접속 주소다. 값이 정규식이라
 * .properties 이스케이프(\\. → \.)를 한 번 놓치면 '.' 와 'd' 로 바뀌어 아무 주소도 맞지 않거나 엉뚱한 주소가 맞는다.
 * 부팅은 그대로 되고 감사 로그 IP 만 조용히 틀어지므로, 실제로 로드된 값으로 맞는 대역을 확인한다.
 * (Caddy → Next → Spring 경로의 실제 동작은 통합 환경에서 실측했다 — 이 테스트는 설정값만 본다.)
 */
@DisplayName("운영 프로파일 클라이언트 IP 설정")
class ProdForwardedHeadersSettingsTest {

    private static Properties prod() throws IOException {
        return PropertiesLoaderUtils.loadProperties(new ClassPathResource("application-prod.properties"));
    }

    private static Pattern internalProxies() throws IOException {
        return Pattern.compile(prod().getProperty("server.tomcat.remoteip.internal-proxies"));
    }

    @Test
    @DisplayName("forward-headers-strategy 는 native(Tomcat RemoteIpValve)다")
    void strategyIsNative() throws IOException {
        assertThat(prod().getProperty("server.forward-headers-strategy")).isEqualTo("native");
    }

    // 운영 compose 네트워크(deploy/compose.prod.yml networks.default.ipam: 172.30.0.0/24)와 같은 대역이어야 한다.
    @ParameterizedTest(name = "{0} 은 신뢰한다(운영 compose 네트워크 172.30.0.0/24)")
    @ValueSource(strings = {"172.30.0.1", "172.30.0.4", "172.30.0.254"})
    void trustsComposeNetwork(String address) throws IOException {
        assertThat(internalProxies().matcher(address).matches()).isTrue();
    }

    @ParameterizedTest(name = "{0} 은 신뢰하지 않는다")
    @ValueSource(strings = {
            "10.0.0.5",        // 같은 VPC 의 다른 호스트 — Tomcat 기본값이면 신뢰된다
            "192.168.0.10",
            "127.0.0.1",
            "172.17.0.2",      // Docker 기본 bridge 등 다른 Docker 네트워크
            "172.30.1.4",      // /24 바로 밖
            "172.31.0.10",     // AWS 기본 VPC 대역
            "203.0.113.7",
            "172.30.0.4.5",    // 끝까지 맞아야 한다
            "172x30x0x4",      // 이스케이프가 빠져 '.' 가 아무 문자에 맞으면 신뢰된다
    })
    void doesNotTrustOtherAddresses(String address) throws IOException {
        assertThat(internalProxies().matcher(address).matches()).isFalse();
    }
}
