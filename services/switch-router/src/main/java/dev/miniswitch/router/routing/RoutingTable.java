package dev.miniswitch.router.routing;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Tabla de ruteo versionada: prefijos de BIN (1 a 11 digitos, IIN de 6 u 8 en la practica) a emisor.
 * Gana el prefijo mas largo. Es inmutable: un cambio de tabla es una version nueva (se loguea la
 * version usada en cada decision para poder reconstruirla en una conciliacion).
 */
public final class RoutingTable {

    public record Route(String prefix, String issuerId) {
        public Route {
            Objects.requireNonNull(issuerId, "issuerId");
            if (prefix == null || !prefix.matches("\\d{1,11}")) {
                throw new IllegalArgumentException("prefijo de BIN invalido: " + prefix);
            }
        }
    }

    private final String version;
    private final List<Route> routes;

    public RoutingTable(String version, List<Route> routes) {
        this.version = Objects.requireNonNull(version, "version");
        this.routes = routes.stream().sorted(Comparator.comparingInt((Route r) -> r.prefix().length()).reversed())
                .toList();
        long distinct = routes.stream().map(Route::prefix).distinct().count();
        if (distinct != routes.size()) {
            throw new IllegalArgumentException("prefijos duplicados en la tabla " + version);
        }
    }

    /** @param panOrToken el token preserva el BIN, asi que el router nunca necesita el PAN. */
    public Optional<String> resolve(String panOrToken) {
        return routes.stream().filter(r -> panOrToken.startsWith(r.prefix())).map(Route::issuerId).findFirst();
    }

    public String version() {
        return version;
    }
}
