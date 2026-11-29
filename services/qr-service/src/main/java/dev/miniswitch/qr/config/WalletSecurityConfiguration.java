package dev.miniswitch.qr.config;

import dev.miniswitch.qr.adapter.ratelimit.LocalRateLimiter;
import dev.miniswitch.qr.adapter.ratelimit.ProofReplayGuard;
import dev.miniswitch.qr.adapter.ratelimit.ResilientStores;
import dev.miniswitch.qr.adapter.ratelimit.ValkeyRateLimiter;
import dev.miniswitch.qr.adapter.web.WalletFilters;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.spring.SwitchTls;
import io.lettuce.core.SslOptions;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientOptionsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.session.DisableEncodeUrlFilter;
import org.springframework.web.client.RestTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;

/**
 * Wallet (ADR 0019, ADR 0034): {@code /v1/wallets/**} solo con access tokens del realm ligados por DPoP, de esa
 * wallet y con el scope de la operacion; rate limiting por IP y por usuario. El resto de las rutas no cambia: su
 * identidad es el certificado mTLS y la decide el controlador (ADR 0018).
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableConfigurationProperties(WalletSecurityProperties.class)
public class WalletSecurityConfiguration {

    @Bean
    ResilientStores walletStores(StringRedisTemplate redis, Clock clock, MeterRegistry meters) {
        return new ResilientStores(new ValkeyRateLimiter(redis), new LocalRateLimiter(clock),
                new ProofReplayGuard.Valkey(redis), new ProofReplayGuard.Local(clock), clock, meters);
    }

    /*
     * CSRF (java:S4502): solo aplica a credenciales que el navegador manda solo (cookies, sesion). La wallet se
     * autentica con un header Authorization DPoP + un proof firmado por pedido (un sitio ajeno no puede fabricarlo) y
     * la cadena es STATELESS, sin cookies. Las demas rutas son de terminales (ATM, no navegadores) y servicios por mTLS.
     */
    @Bean
    @Order(1)
    @SuppressWarnings("java:S4502")
    SecurityFilterChain walletChain(HttpSecurity http, JwtDecoder walletJwtDecoder, WalletSecurityProperties p,
                                    ResilientStores stores, MeterRegistry meters) throws Exception {
        http.securityMatcher("/v1/wallets/**")
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable())
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.POST, "/v1/wallets/{walletId}/qr/withdrawals")
                        .access(walletWith("qr:withdraw"))
                        .requestMatchers(HttpMethod.POST, "/v1/wallets/{walletId}/qr/deposits")
                        .access(walletWith("qr:deposit"))
                        .requestMatchers(HttpMethod.GET, "/v1/wallets/{walletId}/qr/sessions/{id}")
                        .access(walletWith("qr:read"))
                        .anyRequest().denyAll())
                .oauth2ResourceServer(o -> o
                        .jwt(j -> j.decoder(walletJwtDecoder))
                        // RFC 9449: proof con la clave de cnf.jkt, htm/htu de este pedido, ath del token, iat reciente
                        .dPoP(org.springframework.security.config.Customizer.withDefaults())
                        .authenticationEntryPoint((req, res, e) -> WalletFilters.unauthorized(res, "unauthorized"))
                        .accessDeniedHandler((req, res, e) -> {
                            res.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            res.setContentType("application/json");
                            res.getWriter().write("{\"error\":\"forbidden\"}");
                        }))
                .addFilterBefore(new WalletFilters.PerIp(stores.limiter(), p.ipPerMinute(), meters),
                        DisableEncodeUrlFilter.class)
                .addFilterBefore(new WalletFilters.RejectBearer(), BearerTokenAuthenticationFilter.class)
                .addFilterAfter(new WalletFilters.PerUser(stores.limiter(), stores.replay(), p.proofReplayWindow(),
                        p.createPerMinute(), p.readPerMinute(), meters), AuthorizationFilter.class);
        return http.build();
    }

    /**
     * Detras del ALB (M6, ADR 0035): antes que Spring Security, para que el rate limiting por IP y el {@code htu}
     * del proof DPoP vean al cliente y la URL publica. Sin {@code qr.trusted-proxies} no cambia nada.
     */
    @Bean
    org.springframework.boot.web.servlet.FilterRegistrationBean<dev.miniswitch.qr.adapter.web.TrustedProxyFilter>
    trustedProxyFilter(@org.springframework.beans.factory.annotation.Value("${qr.trusted-proxies:}")
                       java.util.List<String> proxies) {
        var reg = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
                new dev.miniswitch.qr.adapter.web.TrustedProxyFilter(proxies));
        reg.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE);
        reg.addUrlPatterns("/v1/wallets/*");
        return reg;
    }

    /** Terminales, interna, errores: sin cambios (mTLS, ADR 0018); Spring Security no decide nada aca. */
    @Bean
    @Order(2)
    @SuppressWarnings("java:S4502")   // ver walletChain: sin cookies ni sesion
    SecurityFilterChain restChain(HttpSecurity http) throws Exception {
        http.csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .formLogin(f -> f.disable())
                .httpBasic(b -> b.disable())
                .logout(l -> l.disable())
                .authorizeHttpRequests(a -> a.anyRequest().permitAll());
        return http.build();
    }

    /** W7 y W8: el token es de esta wallet ({@code wallet_id} == {@code {walletId}}) y trae el scope. */
    static AuthorizationManager<RequestAuthorizationContext> walletWith(String scope) {
        String authority = "SCOPE_" + scope;
        return (auth, ctx) -> {
            if (!(auth.get() instanceof JwtAuthenticationToken t)) {
                return new AuthorizationDecision(false);
            }
            Collection<? extends GrantedAuthority> granted = t.getAuthorities();
            boolean hasScope = granted.stream().anyMatch(g -> authority.equals(g.getAuthority()));
            String wallet = t.getToken().getClaimAsString("wallet_id");
            return new AuthorizationDecision(hasScope && wallet != null
                    && wallet.equals(ctx.getVariables().get("walletId")));
        };
    }

    /**
     * W6: firma del realm (JWKS por HTTPS con la CA de servicios), {@code iss} exacto, {@code aud}, vigencia y
     * {@code cnf.jkt} (ligado por DPoP; la coincidencia con la clave del proof la verifica Spring Security).
     */
    @Bean
    JwtDecoder walletJwtDecoder(WalletSecurityProperties p, SwitchTls tls) {
        if (p.issuer() == null || p.issuer().isBlank() || p.jwkSetUri() == null || p.jwkSetUri().isBlank()) {
            throw new IllegalStateException("faltan qr.wallet.issuer y qr.wallet.jwk-set-uri (ADR 0019)");
        }
        RestTemplate http = new RestTemplate(tls.httpRequestFactory(Duration.ofSeconds(3), Duration.ofSeconds(5)));
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(p.jwkSetUri())
                .restOperations(http)
                .jwsAlgorithms(a -> {
                    a.add(SignatureAlgorithm.ES256);
                    a.add(SignatureAlgorithm.PS256);
                })
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(p.clockSkew()),
                new JwtIssuerValidator(p.issuer()),
                new JwtClaimValidator<Collection<String>>("aud", aud -> aud != null && aud.contains(p.audience())),
                new JwtClaimValidator<Object>("cnf", cnf -> cnf instanceof Map<?, ?> m && m.get("jkt") != null),
                new JwtClaimValidator<String>("wallet_id", w -> w != null && !w.isBlank()),
                new JwtClaimValidator<String>("sub", s -> s != null && !s.isBlank())));
        return decoder;
    }

    /** Valkey con TLS 1.3 y el certificado del servicio (ADR 0018, ADR 0034). */
    @Bean
    LettuceClientOptionsBuilderCustomizer valkeyTls(SwitchTls tls) {
        return builder -> {
            if (tls.enabled()) {
                TlsMaterial m = tls.material();
                builder.sslOptions(SslOptions.builder()
                        .keyManager(m.keyManagerFactory())
                        .trustManager(m.trustManagerFactory(TlsMaterial.Trust.SERVICES))
                        .protocols(TlsMaterial.PROTOCOL)
                        .build());
            }
        };
    }
}
