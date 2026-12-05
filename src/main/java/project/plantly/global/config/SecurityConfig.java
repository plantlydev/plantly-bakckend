package project.plantly.global.config;


import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import project.plantly.domain.user.repository.UserRepository;
import project.plantly.global.security.CustomUserDetailsService;
import project.plantly.global.security.SessionUserRevalidationFilter;
import project.plantly.global.security.handler.LocalLoginDisabledFilter;
import project.plantly.global.security.handler.RestAccessDeniedHandler;
import project.plantly.global.security.handler.RestAuthenticationEntryPoint;
import project.plantly.global.security.handler.RestLogoutSuccessHandler;
import project.plantly.global.security.oauth2.OAuth2LoginFailureHandler;
import project.plantly.global.security.oauth2.OAuth2LoginSuccessHandler;
import project.plantly.global.security.oauth2.PlantlyOAuth2UserService;
import project.plantly.global.security.oauth2.WithdrawalAuthorization;

import java.util.List;

@RequiredArgsConstructor
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private final CustomUserDetailsService customUserDetailsService;
    private final RestAuthenticationEntryPoint authenticationEntryPoint;
    private final RestAccessDeniedHandler accessDeniedHandler;
    private final RestLogoutSuccessHandler logoutSuccessHandler;

    // 소셜 로그인(OAuth2) 부품 — global/security/oauth2, OAuth2ClientConfig 참고
    private final PlantlyOAuth2UserService oauth2UserService;
    private final OAuth2LoginSuccessHandler oauth2LoginSuccessHandler;
    private final OAuth2LoginFailureHandler oauth2LoginFailureHandler;
    private final OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> authorizationCodeTokenResponseClient;
    private final OAuth2AuthorizedClientRepository authorizedClientRepository;
    private final ClientRegistrationRepository clientRegistrationRepository;

    @Value("${app.cors.allowed-origins}")
    private List<String> allowedOrigins;

    @Value("${app.frontend.base-url}")
    private String frontendBaseUrl;

    // 자체(이메일·비밀번호) 로그인·회원가입 허용 여부. 운영 기본값 false(소셜 전용), 로컬·테스트만 true.
    @Value("${app.auth.local-login-enabled}")
    private boolean localLoginEnabled;

    // 세션 쿠키의 secure 와 같은 값을 CSRF 쿠키에도 쓴다(운영 true). 쿠키 정책을 한 곳에서 정하려고 같은 키를 읽는다.
    // CookieCsrfTokenRepository 기본은 request.isSecure() 인데, 운영은 앞단 프록시와 Spring 사이가 http 라 꺼진다.
    @Value("${server.servlet.session.cookie.secure:false}")
    private boolean secureCookies;

    private final ObjectMapper objectMapper;

    // 세션 재검증(SessionUserRevalidationFilter)이 요청마다 사용자 상태·역할을 다시 읽는 데 쓴다.
    private final UserRepository userRepository;

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                // CORS: FE/BE origin이 다를 때 자격증명(쿠키) 포함 요청 허용
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))

                // CSRF: SPA 대응 - 토큰을 읽을 수 있는 쿠키(XSRF-TOKEN)로 발급
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfTokenRepository())
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))

                // HSTS 는 TLS 를 끝내는 Caddy 가 정한다(deploy/Caddyfile, 정책·이유는 deploy/README 'HSTS').
                // 운영은 전달 헤더(X-Forwarded-Proto)로 요청을 https 로 보므로 Spring Security 가 기본값
                // (max-age 1년 + includeSubDomains)을 따로 붙인다 — 정책이 둘이 되고 헤더가 겹친다. 여기서는 HSTS 만 끈다.
                // 나머지 기본 보안 헤더(X-Content-Type-Options·X-Frame-Options·Cache-Control 등)는 그대로다.
                .headers(headers -> headers.httpStrictTransportSecurity(hsts -> hsts.disable()))

                // AuthenticationManager 를 HttpSecurity 에 명시하지 않는다. 명시하면 각 설정(oauth2Login 등)이
                // http.authenticationProvider(...) 로 등록하는 provider 가 무시된다(HttpSecurity.beforeConfigure).
                // 커스텀 로그인(AuthService)은 아래 authenticationManager() 빈을 직접 주입받아 쓴다.

                // 인증 컨텍스트를 세션에 저장/로드할 저장소 (AuthService와 동일 빈 사용)
                .securityContext(sc -> sc.securityContextRepository(securityContextRepository()))

                // 세션: 필요 시 생성 + 세션 고정 보호(기본 changeSessionId)
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)
                        .sessionFixation(fixation -> fixation.changeSessionId()))

                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST, "/api/v1/users/sign-up", "/api/v1/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/csrf").permitAll()
                        // 소셜 가입 화면의 API. 로그인 전에 호출되고, 근거는 세션의 가입 대기 정보다(없으면 401 SIGNUP_SESSION_EXPIRED).
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/social/pending").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/social/signup").permitAll()
                        // 인증 옵션 목록은 누구에게나 허용 — 검색 필터 패널은 비로그인도 쓴다.
                        // (/api/v1/admin/certifications 와 경로가 달라 관리자 경로는 영향 없다)
                        .requestMatchers(HttpMethod.GET, "/api/v1/certifications").permitAll()
                        // 산업 옵션 목록도 같은 이유로 공개 — 검색 패싯(industryIds)의 선택지다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/industries").permitAll()
                        // 카테고리 트리도 같은 이유로 공개 — 검색 패싯(categoryIds)의 선택지다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/categories").permitAll()
                        // 국가 목록도 공개. 검색 패싯은 아니고 등록/수정 폼의 수출국 선택지다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/countries").permitAll()
                        // 국내 지역 트리도 공개 — 등록/수정 폼의 커버리지 선택지이자 향후 검색 패싯이다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/domestic-regions").permitAll()
                        // 고정 선택지 카탈로그(TRL·견적방식)도 공개. 등록 폼은 로그인 뒤에 열리지만, 같은 라벨을
                        // 공개 상세 화면이 값을 그리는 데도 쓴다(trlLevel: "MASS_PRODUCTION" → "양산 적용 가능").
                        // 공개 상세가 익명에게 열려 있으므로 여기 인증을 걸면 로그인한 사람에게만 라벨이 보인다.
                        // (제약 조회 /meta/constraints 는 폼 전용이라 반대로 인증이 필요한 채로 둔다)
                        .requestMatchers(HttpMethod.GET, "/api/v1/meta/options").permitAll()
                        // 업로드된 이미지 서빙은 공개. 이 파일들은 공개 회사 상세/카드에 실려 나가므로
                        // 인증을 걸면 브라우저의 <img> 가 읽지 못한다. 반대로 업로드(POST /api/v1/uploads)는
                        // 아래 anyRequest().authenticated() 에 그대로 걸려 로그인이 필요하다 - 여기서 여는 것은
                        // 읽기뿐이고, key 가 UUID 라 주소를 모르면 발행 전 초안 이미지에 닿을 수도 없다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/files/{key}").permitAll()
                        // 공개 회사 목록/검색은 누구에게나 허용. (단일 세그먼트라 /{id}·/private·/admin 과 구분된다)
                        .requestMatchers(HttpMethod.GET, "/api/v1/companies").permitAll()
                        // 메인 화면 노출 영역(스팟라이트/추천)도 공개. /{id} permitAll 로도 통과하지만,
                        // 'my'/'favorites' 와 나란히 두어 단일 세그먼트 경로의 의도를 한 곳에서 읽히게 한다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/companies/showcase").permitAll()
                        // 현황 지표도 공개. 로그인 여부와 무관한 집계 숫자만 나간다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/companies/stats").permitAll()
                        // 내 회사 목록은 인증 필수. /{id} permitAll 이 'my' 도 단일 세그먼트로 잡으므로 반드시 그 앞에 둔다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/companies/my").authenticated()
                        // 내 즐겨찾기 목록도 인증 필수. 'my' 와 같은 이유로 /{id} permitAll 앞에 둔다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/companies/favorites").authenticated()
                        // 내 임시저장 초안 목록도 인증 필수. 'my' 와 같은 이유로 /{id} permitAll 앞에 둔다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/companies/drafts").authenticated()
                        // 공개 회사 상세 조회는 누구에게나 허용(공개 안전 필드만 반환). 소유자 전용(.../private)·관리자 경로는 제외된다.
                        .requestMatchers(HttpMethod.GET, "/api/v1/companies/{id}").permitAll()
                        // 관리자 전용 엔드포인트 추가 시: .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())

                // remember-me 는 첫 배포에서 비활성화한다 — 세션 인증만 유지한다(유휴 만료는 server.servlet.session.timeout).
                // 쿠키 발급도, 쿠키를 통한 자동 복구도 하지 않는다. 재도입 시 .rememberMe(...) 를 다시 붙인다
                // (CustomRememberMeServices 참고).

                // 소셜 로그인(네이버). 경로는 프레임워크 기본값이다.
                //   인가 시작: GET /oauth2/authorization/{registrationId} → 제공자 로그인 화면으로 302
                //   콜백:     GET /login/oauth2/code/{registrationId}     → 토큰 교환 → 사용자 정보 → 판정 → 세션 저장
                // 두 경로 모두 인가 규칙(authorizeHttpRequests)보다 앞선 필터가 처리하므로 permitAll 이 필요 없다.
                // 세션 ID 교체·CSRF 토큰 교체·SecurityContext 저장(위 securityContextRepository)도 필터가 한다.
                .oauth2Login(oauth2 -> oauth2
                        // 로그인 화면은 프론트다. 지정하지 않으면 스프링이 백엔드 /login 에 기본 로그인 페이지를 만든다.
                        // (미인증 API 의 401 JSON 은 아래 exceptionHandling 의 진입점이 그대로 맡는다)
                        .loginPage(frontendBaseUrl + "/login")
                        .authorizedClientRepository(authorizedClientRepository)
                        // 탈퇴 본인 확인을 일반 로그인과 구분하는 전용 인가 요청(?withdrawal=난수 → state 에 묶음).
                        .authorizationEndpoint(authorization -> authorization
                                .authorizationRequestResolver(new WithdrawalAuthorization.Resolver(clientRegistrationRepository))
                                .authorizationRequestRepository(new WithdrawalAuthorization.Repository()))
                        .tokenEndpoint(token -> token.accessTokenResponseClient(authorizationCodeTokenResponseClient))
                        .userInfoEndpoint(userInfo -> userInfo.userService(oauth2UserService))
                        .successHandler(oauth2LoginSuccessHandler)
                        .failureHandler(oauth2LoginFailureHandler))

                // 로그아웃: 세션 무효화 + 쿠키 제거.
                // remember-me 쿠키는 .rememberMe() 가 있을 때 RememberMeServices 가 LogoutHandler 로 지워 줬지만,
                // 이제 그 핸들러가 없으므로 예전에 발급된 쿠키도 여기서 명시적으로 만료시킨다.
                .logout(logout -> logout
                        .logoutUrl("/api/v1/auth/logout")
                        .invalidateHttpSession(true)
                        .clearAuthentication(true)
                        .deleteCookies("JSESSIONID", "remember-me")
                        .logoutSuccessHandler(logoutSuccessHandler))

                // 필터 단계 인증/인가 실패를 동일 ApiResponse 포맷으로 매핑
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler));
        // X-Frame-Options 는 기본값(DENY)을 쓴다. 예전엔 h2-console iframe 때문에 sameOrigin 으로 풀었지만
        // H2 는 이제 테스트 클래스패스에만 있고 콘솔을 쓰는 곳이 없다.

        // 자체 로그인이 꺼져 있으면 로그인·회원가입 API 를 404 로 막는다(LocalLoginDisabledFilter).
        // 위 permitAll 은 켜져 있을 때를 위한 것이고, 꺼져 있으면 요청이 그 규칙까지 가지 않는다.
        if (!localLoginEnabled) {
            http.addFilterBefore(new LocalLoginDisabledFilter(objectMapper), CsrfFilter.class);
        }

        // 로그인된 세션이 지금도 ACTIVE 이고 역할이 같은지 요청마다 확인한다. 아니면 세션을 끊고 익명으로 진행한다.
        // 세션에서 컨텍스트를 꺼낸 뒤·익명 토큰을 넣기 전 자리여야 한다 → AnonymousAuthenticationFilter 앞.
        http.addFilterBefore(new SessionUserRevalidationFilter(userRepository), AnonymousAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public AuthenticationManager authenticationManager() {
        DaoAuthenticationProvider daoProvider = new DaoAuthenticationProvider(customUserDetailsService);
        daoProvider.setPasswordEncoder(passwordEncoder());

        return new ProviderManager(daoProvider);
    }

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    private CookieCsrfTokenRepository csrfTokenRepository() {
        CookieCsrfTokenRepository repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookieCustomizer(cookie -> cookie.secure(secureCookies));
        return repository;
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(allowedOrigins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(true); // 세션 쿠키 전송 허용
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}