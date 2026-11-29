package dev.miniswitch.wallet;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Las piezas del flujo FAPI 2.0 de la wallet (ADR 0019), sin red: PKCE (RFC 7636), aserciones {@code private_key_jwt}
 * (RFC 7523), proofs DPoP (RFC 9449), el formulario de login del realm y la respuesta de autorizacion con
 * {@code state} e {@code iss} (RFC 9207).
 */
final class Fapi {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Pattern ACTION = Pattern.compile("action=\"([^\"]{1,4096})\"");

    private Fapi() {
    }

    static String random(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return B64URL.encodeToString(b);
    }

    /** {@code code_challenge} S256 de {@code verifier}. */
    static String challenge(String verifier) {
        return B64URL.encodeToString(sha256(verifier));
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Asercion del cliente: iss = sub = client_id, aud = el issuer del realm (FAPI 2.0), vida corta, jti unico. */
    static String clientAssertion(ECKey clientKey, String clientId, String issuer) {
        Instant now = Instant.now();
        JWTClaimsSet c = new JWTClaimsSet.Builder().issuer(clientId).subject(clientId).audience(issuer)
                .jwtID(UUID.randomUUID().toString()).issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(Duration.ofSeconds(60)))).build();
        return sign(new JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType.JWT).keyID(clientKey.getKeyID()),
                c, clientKey);
    }

    /** Proof DPoP para {@code method url}; con {@code accessToken}, su {@code ath}. */
    static String proof(ECKey dpopKey, String method, String url, String accessToken) {
        JWTClaimsSet.Builder c = new JWTClaimsSet.Builder().jwtID(UUID.randomUUID().toString())
                .claim("htm", method).claim("htu", url).issueTime(new Date());
        if (accessToken != null) {
            c.claim("ath", B64URL.encodeToString(sha256(accessToken)));
        }
        return sign(new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType("dpop+jwt"))
                .jwk(dpopKey.toPublicJWK()), c.build(), dpopKey);
    }

    private static String sign(JWSHeader.Builder header, JWTClaimsSet claims, ECKey key) {
        try {
            SignedJWT jwt = new SignedJWT(header.build(), claims);
            jwt.sign(new ECDSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    static String thumbprint(ECKey key) {
        try {
            return key.computeThumbprint().toString();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    static String form(Map<String, String> fields) {
        return fields.entrySet().stream()
                .map(e -> enc(e.getKey()) + "=" + enc(e.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** La URL del formulario de login del realm (el {@code action} viene con entidades HTML). */
    static String loginAction(String html) {
        // sin regex sobre todo el HTML (backtracking): el tag <form ...> que tiene id="kc-form-login" y su action
        int id = html.indexOf("id=\"kc-form-login\"");
        int start = id < 0 ? -1 : html.lastIndexOf("<form", id);
        int end = start < 0 ? -1 : html.indexOf('>', id);
        if (end < 0) {
            throw new IllegalStateException("la pagina de autorizacion no trae el formulario de login");
        }
        Matcher m = ACTION.matcher(html.substring(start, end));
        if (!m.find()) {
            throw new IllegalStateException("el formulario de login no trae action");
        }
        return m.group(1).replace("&amp;", "&");
    }

    static Map<String, String> query(URI uri) {
        Map<String, String> out = new LinkedHashMap<>();
        String q = uri.getRawQuery();
        if (q == null) {
            return out;
        }
        for (String part : q.split("&")) {
            int i = part.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? part : part.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8);
            out.put(k, v);
        }
        return out;
    }

    /**
     * El {@code code} de la respuesta de autorizacion, solo si vuelve a nuestra redirect URI con nuestro
     * {@code state} y el {@code iss} del realm (RFC 9207: defensa contra mix-up).
     */
    static String code(URI callback, String redirectUri, String state, String issuer) {
        if (!callback.toString().startsWith(redirectUri + "?")) {
            throw new IllegalStateException("la autorizacion no volvio a la redirect URI");
        }
        Map<String, String> q = query(callback);
        if (q.containsKey("error")) {
            throw new IllegalStateException("autorizacion rechazada: " + q.get("error"));
        }
        if (!state.equals(q.get("state"))) {
            throw new IllegalStateException("state distinto");
        }
        if (!issuer.equals(q.get("iss"))) {
            throw new IllegalStateException("iss distinto en la respuesta de autorizacion");
        }
        String code = q.get("code");
        if (code == null || code.isBlank()) {
            throw new IllegalStateException("la respuesta de autorizacion no trae code");
        }
        return code;
    }
}
