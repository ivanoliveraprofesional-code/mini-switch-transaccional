package dev.miniswitch.wallet;

import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * La wallet de prueba (ADR 0019): OAuth 2.1 / FAPI 2.0 contra el realm {@code mini-switch} con PAR, PKCE S256,
 * {@code private_key_jwt} y un access token ligado por DPoP a una clave efimera; despues, pedidos DPoP a qr-service.
 * Cada paso queda expuesto para que los tests del realm (K1-K6) puedan romper uno a la vez.
 */
public final class WalletClient {

    public static final String CLIENT_ID = "wallet-app";
    public static final String REDIRECT_URI = "https://wallet.mini-switch.local/callback";
    public static final String SCOPES = "qr:withdraw qr:deposit qr:read";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Como se autentica el cliente en PAR y token (los negativos de K4 usan los que no son JWT). */
    public enum ClientAuth { PRIVATE_KEY_JWT, NONE, SECRET }

    /** Lo que queda despues del login: el token y la clave DPoP a la que esta ligado. */
    public record Login(String accessToken, String tokenType, ECKey dpopKey, JsonNode claims) {
    }

    /** Una respuesta HTTP (para las aserciones y para la demo). */
    public record Reply(int status, String body, Optional<String> location) {
    }

    private final String issuer;
    private final ECKey clientKey;
    private final HttpClient http;
    private final JsonNode metadata;

    public WalletClient(String issuer, SSLContext tls, ECKey clientKey) {
        this.issuer = issuer;
        this.clientKey = clientKey;
        this.http = HttpClient.newBuilder().sslContext(tls).cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build();
        this.metadata = JSON.readTree(send(HttpRequest.newBuilder(URI.create(issuer + "/.well-known/openid-configuration"))
                .GET().build()).body());
    }

    public String endpoint(String name) {
        String url = metadata.path(name).asString();
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("el realm no publica " + name);
        }
        return url;
    }

    // ------------------------------------------------------------------------------------------------ flujo

    /** K1: el flujo completo. */
    public Login login(String user, String password) {
        ECKey dpop = newKey();
        String verifier = Fapi.random(48);
        String state = Fapi.random(16);
        Reply par = par(Map.of("code_challenge", Fapi.challenge(verifier), "code_challenge_method", "S256",
                "state", state, "dpop_jkt", Fapi.thumbprint(dpop)), ClientAuth.PRIVATE_KEY_JWT);
        if (par.status() != 201) {
            throw new IllegalStateException("PAR rechazado: " + par.status() + " " + par.body());
        }
        String requestUri = JSON.readTree(par.body()).path("request_uri").asString();
        URI callback = authorize(Map.of("client_id", CLIENT_ID, "request_uri", requestUri), user, password);
        String code = Fapi.code(callback, REDIRECT_URI, state, issuer);
        Reply token = token(code, verifier, dpop, ClientAuth.PRIVATE_KEY_JWT);
        if (token.status() != 200) {
            throw new IllegalStateException("token rechazado: " + token.status() + " " + token.body());
        }
        JsonNode t = JSON.readTree(token.body());
        String at = t.path("access_token").asString();
        return new Login(at, t.path("token_type").asString(), dpop, claims(at));
    }

    /** PAR (RFC 9126) con los parametros base de la wallet mas {@code extra}. */
    public Reply par(Map<String, String> extra, ClientAuth auth) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("response_type", "code");
        f.put("client_id", CLIENT_ID);
        f.put("redirect_uri", REDIRECT_URI);
        f.put("scope", SCOPES);
        f.putAll(extra);
        clientAuth(f, auth);
        return post(endpoint("pushed_authorization_request_endpoint"), f, null);
    }

    /**
     * El navegador de la wallet: abre la autorizacion con {@code params}, completa el login y devuelve la redirect
     * con el code. Si el realm no muestra el login (p. ej. rechaza el pedido), devuelve la URI de error o lanza.
     */
    public URI authorize(Map<String, String> params, String user, String password) {
        Reply page = follow(get(endpoint("authorization_endpoint") + "?" + Fapi.form(params)));
        Optional<String> left = page.location();
        if (left.isPresent()) {
            return URI.create(left.get());   // salio del realm: a la redirect URI (con code o error)
        }
        if (page.status() != 200) {
            throw new IllegalStateException("autorizacion rechazada: " + page.status());
        }
        Reply login = follow(post(Fapi.loginAction(page.body()), Map.of("username", user, "password", password,
                "credentialId", ""), null));
        return URI.create(login.location().orElseThrow(() -> new IllegalStateException("login rechazado")));
    }

    /** Sigue las redirecciones dentro del realm (como el navegador) hasta una pagina o una salida del realm. */
    private Reply follow(Reply r) {
        String origin = URI.create(issuer).resolve("/").toString();
        for (int hops = 0; hops < 10; hops++) {
            Optional<String> location = r.location();
            if (location.isEmpty()) {
                return r;
            }
            URI next = URI.create(origin).resolve(location.get());
            if (!next.toString().startsWith(origin)) {
                return new Reply(r.status(), r.body(), Optional.of(next.toString()));
            }
            r = get(next.toString());
        }
        return r;
    }

    /** Token con el code; {@code dpop == null}: sin proof (K5). */
    public Reply token(String code, String verifier, ECKey dpop, ClientAuth auth) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("grant_type", "authorization_code");
        f.put("code", code);
        f.put("redirect_uri", REDIRECT_URI);
        f.put("client_id", CLIENT_ID);
        if (verifier != null) {
            f.put("code_verifier", verifier);
        }
        clientAuth(f, auth);
        String url = endpoint("token_endpoint");
        return post(url, f, dpop == null ? null : Fapi.proof(dpop, "POST", url, null));
    }

    private void clientAuth(Map<String, String> f, ClientAuth auth) {
        switch (auth) {
            case PRIVATE_KEY_JWT -> {
                f.put("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer");
                f.put("client_assertion", Fapi.clientAssertion(clientKey, CLIENT_ID, issuer));
            }
            case SECRET -> f.put("client_secret", "un-secreto-cualquiera");
            case NONE -> {
                // solo client_id: cliente publico
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ qr-service

    /** Un pedido a qr-service como lo hace la app: {@code Authorization: DPoP} + un proof nuevo. */
    public Reply call(Login login, String method, String url, String jsonBody) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Authorization", "DPoP " + login.accessToken())
                .header("DPoP", Fapi.proof(login.dpopKey(), method, url, login.accessToken()));
        if (jsonBody != null) {
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return reply(send(b.build()));
    }

    // ------------------------------------------------------------------------------------------------ HTTP

    private Reply get(String url) {
        return reply(send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build()));
    }

    private Reply post(String url, Map<String, String> form, String dpopProof) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(Fapi.form(form)));
        if (dpopProof != null) {
            b.header("DPoP", dpopProof);
        }
        return reply(send(b.build()));
    }

    private static Reply reply(HttpResponse<String> r) {
        return new Reply(r.statusCode(), r.body(), r.headers().firstValue("Location"));
    }

    private HttpResponse<String> send(HttpRequest r) {
        try {
            return http.send(r, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("sin respuesta de " + r.uri().getHost(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Los claims del access token (sin verificar: es para mostrar y para los tests; lo verifica qr-service). */
    static JsonNode claims(String jwt) {
        String[] parts = jwt.split("\\.");
        if (parts.length != 3) {
            throw new IllegalStateException("el access token no es un JWT");
        }
        return JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
    }

    // ------------------------------------------------------------------------------------------------ claves

    public static ECKey newKey() {
        try {
            return new ECKeyGenerator(Curve.P_256).generate();
        } catch (com.nimbusds.jose.JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** La clave del cliente (PKCS#8 PEM) con la publica de su certificado. */
    public static ECKey clientKey(Path keyPem, Path certPem) throws Exception {
        String pem = Files.readString(keyPem).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        ECPrivateKey priv = (ECPrivateKey) KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        X509Certificate cert;
        try (InputStream in = Files.newInputStream(certPem)) {
            cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        return new ECKey.Builder(Curve.P_256, (ECPublicKey) cert.getPublicKey()).privateKey(priv).build();
    }

    /** TLS 1.3 que confia solo en la CA de servicios del switch (el realm y qr-service tienen certificados de ella). */
    public static SSLContext trusting(Path caPem) throws Exception {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        try (InputStream in = Files.newInputStream(caPem)) {
            int i = 0;
            for (var c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                ks.setCertificateEntry("ca" + i++, c);
            }
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /**
     * Demo: {@code WalletClient <issuer> <qr-base> <walletId> withdrawal|deposit <importe>} con WALLET_USER,
     * WALLET_PASSWORD, WALLET_CLIENT_KEY, WALLET_CLIENT_CERT y WALLET_CA. Imprime la respuesta de qr-service.
     */
    public static void main(String[] args) throws Exception {
        if (args.length != 5 || !(args[3].equals("withdrawal") || args[3].equals("deposit"))) {
            throw new IllegalArgumentException("uso: <issuer> <qr-base> <walletId> withdrawal|deposit <importe>");
        }
        WalletClient w = new WalletClient(args[0], trusting(Path.of(env("WALLET_CA"))),
                clientKey(Path.of(env("WALLET_CLIENT_KEY")), Path.of(env("WALLET_CLIENT_CERT"))));
        Login login = w.login(env("WALLET_USER"), env("WALLET_PASSWORD"));
        String path = "/v1/wallets/" + args[2] + "/qr/" + args[3] + "s";
        Reply r = w.call(login, "POST", args[1] + path,
                "{\"amountMinor\":" + Long.parseLong(args[4]) + ",\"currency\":\"032\"}");
        if (r.status() != 201) {
            throw new IllegalStateException("qr-service respondio " + r.status() + " " + r.body());
        }
        System.out.println(r.body());
    }

    private static String env(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("falta " + name);
        }
        return v;
    }
}
