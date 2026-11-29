package dev.miniswitch.tls.testing;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Emisor de identidad de prueba para la wallet (ADR 0019): una clave de realm efimera (ES256) con su JWKS servido por
 * HTTP local, access tokens como los del realm ({@code iss}, {@code aud} qr-service, {@code wallet_id},
 * {@code scope}, {@code cnf.jkt}) y proofs DPoP (RFC 9449). Los tests y los e2e no dependen de Keycloak; el realm se
 * prueba aparte contra un Keycloak real. <b>Solo tests.</b>
 */
public final class WalletTokens implements AutoCloseable {

    public static final String ISSUER = "https://idp.test/realms/mini-switch";
    public static final String AUDIENCE = "qr-service";
    public static final List<String> ALL_SCOPES = List.of("qr:withdraw", "qr:deposit", "qr:read");

    private final ECKey realmKey;
    private final HttpServer jwks;

    private WalletTokens(ECKey realmKey, HttpServer jwks) {
        this.realmKey = realmKey;
        this.jwks = jwks;
    }

    public static WalletTokens start() {
        try {
            ECKey key = newKey();
            byte[] body = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/jwks", ex -> {
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.start();
            return new WalletTokens(key, server);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static ECKey newKey() {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID(UUID.randomUUID().toString()).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    public String jwkSetUri() {
        return "http://127.0.0.1:" + jwks.getAddress().getPort() + "/jwks";
    }

    /** {@code qr.wallet.*} de qr-service apuntando a este emisor. */
    public Map<String, String> springProperties() {
        return Map.of("qr.wallet.issuer", ISSUER, "qr.wallet.jwk-set-uri", jwkSetUri());
    }

    /** Una wallet con su propia clave DPoP y un token con {@code scopes} (todos si no se indica). */
    public Wallet wallet(String walletId, String... scopes) {
        return wallet(walletId, "user-" + walletId, scopes.length == 0 ? ALL_SCOPES : List.of(scopes));
    }

    public Wallet wallet(String walletId, String subject, List<String> scopes) {
        ECKey dpop = newKey();
        return new Wallet(dpop, token(c -> c.subject(subject).claim("wallet_id", walletId)
                .claim("scope", String.join(" ", scopes)).claim("cnf", Map.of("jkt", thumbprint(dpop))), realmKey));
    }

    /** Access token firmado por {@code signer} con los claims base del realm (5 min) y los de {@code custom}. */
    public String token(UnaryOperator<JWTClaimsSet.Builder> custom, ECKey signer) {
        Instant now = Instant.now();
        JWTClaimsSet.Builder c = new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE)
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plus(Duration.ofMinutes(5))))
                .jwtID(UUID.randomUUID().toString());
        return sign(custom.apply(c).build(), signer, JOSEObjectType.JWT);
    }

    public ECKey realmKey() {
        return realmKey;
    }

    static String thumbprint(ECKey k) {
        try {
            return k.computeThumbprint().toString();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    static String sign(JWTClaimsSet claims, ECKey key, JOSEObjectType type) {
        try {
            JWSHeader.Builder h = new JWSHeader.Builder(JWSAlgorithm.ES256).type(type);
            if (type.getType().equals("dpop+jwt")) {
                h.jwk(key.toPublicJWK());
            } else {
                h.keyID(key.getKeyID());
            }
            SignedJWT jwt = new SignedJWT(h.build(), claims);
            jwt.sign(new ECDSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Proof DPoP de {@code key} para {@code method} {@code url} con el {@code ath} de {@code accessToken}. */
    public static String proof(ECKey key, String method, String url, String accessToken) {
        return proof(key, method, url, accessToken, UUID.randomUUID().toString(), Instant.now());
    }

    public static String proof(ECKey key, String method, String url, String accessToken, String jti, Instant iat) {
        JWTClaimsSet.Builder c = new JWTClaimsSet.Builder().jwtID(jti).claim("htm", method).claim("htu", url)
                .issueTime(Date.from(iat));
        if (accessToken != null) {
            c.claim("ath", ath(accessToken));
        }
        return sign(c.build(), key, new JOSEObjectType("dpop+jwt"));
    }

    static String ath(String accessToken) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(h);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Lo que tiene la app de la wallet: su clave DPoP y su access token. */
    public record Wallet(ECKey dpopKey, String accessToken) {

        /** Headers de un pedido correcto: {@code Authorization: DPoP <token>} y un proof nuevo. */
        public Map<String, String> headers(String method, String url) {
            return Map.of("Authorization", "DPoP " + accessToken, "DPoP", proof(dpopKey, method, url, accessToken));
        }
    }

    @Override
    public void close() {
        jwks.stop(0);
    }
}
