import java.net.HttpURLConnection;
import java.net.URI;

/**
 * HEALTHCHECK de la imagen. La imagen runtime es distroless (sin shell, curl ni wget), asi que el chequeo es un
 * programa Java minimo que solo usa java.base. Sale con 0 si el endpoint responde 2xx, 1 en cualquier otro caso.
 * URL por defecto: readiness del puerto de gestion (no esta lista hasta terminar el warm-up, spec preparacion-m4:
 * Compose no da por sano a un servicio que todavia no puede atender); se puede cambiar con HEALTHCHECK_URL.
 */
public final class HealthCheck {

    private HealthCheck() {
    }

    public static void main(String[] args) {
        String url = System.getenv().getOrDefault("HEALTHCHECK_URL",
                "http://127.0.0.1:" + System.getenv().getOrDefault("MANAGEMENT_PORT", "8081")
                        + "/actuator/health/readiness");
        try {
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(3000);
            c.setRequestMethod("GET");
            int status = c.getResponseCode();
            System.exit(status >= 200 && status < 300 ? 0 : 1);
        } catch (Exception e) {
            System.exit(1);
        }
    }
}
