package dev.miniswitch.qr.adapter.web;

import com.nimbusds.jwt.SignedJWT;
import dev.miniswitch.qr.adapter.ratelimit.ProofReplayGuard;
import dev.miniswitch.qr.adapter.ratelimit.RateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.text.ParseException;
import java.time.Duration;
import java.util.Locale;

/** Filtros de la cadena de la wallet (ADR 0019, ADR 0034). Respuestas sin detalle ({@code {"error": "..."}}). */
public final class WalletFilters {

    /** Lo que FAPI 2.0 admite para firmar el proof DPoP (lo anuncia el {@code WWW-Authenticate}). */
    static final String DPOP_CHALLENGE = "DPoP algs=\"ES256 PS256\"";

    private WalletFilters() {
    }

    /** 401 que anuncia DPoP (W1). */
    public static void unauthorized(HttpServletResponse res, String error) throws IOException {
        res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        res.setHeader("WWW-Authenticate", DPOP_CHALLENGE + ", error=\"" + error + "\"");
        json(res, error);
    }

    static void json(HttpServletResponse res, String error) throws IOException {
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"" + error + "\"}");
    }

    static void tooMany(HttpServletResponse res, RateLimiter.Decision d, MeterRegistry meters, String scope)
            throws IOException {
        meters.counter("switch.qr.rate_limited", "scope", scope).increment();
        res.setStatus(429);
        res.setHeader("Retry-After", Long.toString(Math.max(1, (d.retryAfter().toMillis() + 999) / 1000)));
        json(res, "rate_limited");
    }

    /** W10: por IP, antes de mirar el token (lo barato primero). La IP es la de la conexion (sin proxy hasta M6). */
    public static final class PerIp extends OncePerRequestFilter {
        private final RateLimiter limiter;
        private final RateLimiter.Limit limit;
        private final MeterRegistry meters;

        public PerIp(RateLimiter limiter, int perMinute, MeterRegistry meters) {
            this.limiter = limiter;
            this.limit = new RateLimiter.Limit(perMinute, Duration.ofMinutes(1));
            this.meters = meters;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            RateLimiter.Decision d = limiter.acquire("ip:" + req.getRemoteAddr(), limit);
            if (!d.allowed()) {
                tooMany(res, d, meters, "ip");
                return;
            }
            chain.doFilter(req, res);
        }
    }

    /** W2: FAPI 2.0 exige tokens ligados al cliente; un {@code Bearer} no se acepta aunque el token sea valido. */
    public static final class RejectBearer extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            String auth = req.getHeader("Authorization");
            if (auth != null && auth.toLowerCase(Locale.ROOT).startsWith("bearer")) {
                unauthorized(res, "invalid_token");
                return;
            }
            chain.doFilter(req, res);
        }
    }

    /**
     * Despues de autenticar y autorizar: W5 (el {@code jti} del proof DPoP, ya verificado por Spring Security, de un
     * solo uso entre instancias) y W9 (por usuario, crear y consultar por separado).
     */
    public static final class PerUser extends OncePerRequestFilter {
        private final RateLimiter limiter;
        private final ProofReplayGuard replay;
        private final Duration replayWindow;
        private final RateLimiter.Limit create;
        private final RateLimiter.Limit read;
        private final MeterRegistry meters;

        public PerUser(RateLimiter limiter, ProofReplayGuard replay, Duration replayWindow, int createPerMinute,
                       int readPerMinute, MeterRegistry meters) {
            this.limiter = limiter;
            this.replay = replay;
            this.replayWindow = replayWindow;
            this.create = new RateLimiter.Limit(createPerMinute, Duration.ofMinutes(1));
            this.read = new RateLimiter.Limit(readPerMinute, Duration.ofMinutes(1));
            this.meters = meters;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            String jti = proofJti(req.getHeader("DPoP"));
            if (auth == null || jti == null || !replay.firstUse(jti, replayWindow)) {
                unauthorized(res, "invalid_dpop_proof");
                return;
            }
            boolean creating = "POST".equals(req.getMethod());
            String scope = creating ? "create" : "read";
            RateLimiter.Decision d = limiter.acquire("user:" + auth.getName() + ":" + scope, creating ? create : read);
            if (!d.allowed()) {
                tooMany(res, d, meters, scope);
                return;
            }
            chain.doFilter(req, res);
        }

        static String proofJti(String proof) {
            if (proof == null) {
                return null;
            }
            try {
                String jti = SignedJWT.parse(proof).getJWTClaimsSet().getJWTID();
                return jti == null || jti.isBlank() || jti.length() > 256 ? null : jti;
            } catch (ParseException e) {
                return null;
            }
        }
    }
}
