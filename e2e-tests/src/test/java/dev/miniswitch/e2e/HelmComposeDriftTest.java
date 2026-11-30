package dev.miniswitch.e2e;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * El chart de Helm (M6b, ADR 0036) es la traduccion del Compose: si alguien agrega una variable o cambia las redes de
 * un servicio en {@code deploy/compose/compose.yaml} y no lo lleva a {@code deploy/helm/mini-switch/values.yaml}, esto
 * falla (antes de que el despliegue en Kubernetes arranque distinto o con otra segmentacion).
 */
class HelmComposeDriftTest {

    /** Lo del Compose que no aplica en Kubernetes: la observabilidad (no se despliega en el chart). */
    static final Set<String> SOLO_COMPOSE_ENV = Set.of("OTEL_EXPORTER_OTLP_ENDPOINT");
    static final Set<String> SOLO_COMPOSE_NETS = Set.of("obs");

    static Path repo() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("deploy/helm/mini-switch/values.yaml"))) {
            p = p.getParent();
        }
        return p;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> yaml(Path file) throws Exception {
        LoaderOptions o = new LoaderOptions();
        o.setMaxAliasesForCollections(200);
        return (Map<String, Object>) new Yaml(o).load(Files.readString(file));
    }

    @SuppressWarnings("unchecked")
    static Set<String> keys(Object map) {
        return map == null ? Set.of() : new TreeSet<>(((Map<String, Object>) map).keySet());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cadaServicioDelChartTieneElEntornoYLasRedesDelCompose() throws Exception {
        Path root = repo();
        var compose = (Map<String, Map<String, Object>>) yaml(root.resolve("deploy/compose/compose.yaml")).get("services");
        var values = yaml(root.resolve("deploy/helm/mini-switch/values.yaml"));
        var components = (Map<String, Map<String, Object>>) values.get("components");
        Set<String> common = keys(values.get("commonEnv"));
        assertThat(components).isNotEmpty();

        for (var e : components.entrySet()) {
            String name = e.getKey();
            Map<String, Object> c = e.getValue();
            Map<String, Object> s = compose.get(name);
            assertThat(s).as("%s esta en el chart y no en el Compose", name).isNotNull();

            Set<String> helmEnv = new HashSet<>(keys(c.get("env")));
            helmEnv.addAll(keys(c.get("secretEnv")));
            if (Boolean.TRUE.equals(c.get("commonEnv"))) {
                helmEnv.addAll(common);
            }
            Set<String> composeEnv = new TreeSet<>(keys(s.get("environment")));
            composeEnv.removeAll(SOLO_COMPOSE_ENV);
            if (name.equals("kafka")) {
                // el chart arma KAFKA_SCRAM_CREDENTIALS con $(VAR) a partir de un secreto por servicio
                assertThat(helmEnv).contains("KAFKA_SCRAM_CREDENTIALS");
            }
            assertThat(helmEnv).as("variables de %s que el Compose tiene y el chart no", name)
                    .containsAll(composeEnv);

            Object nets = s.get("networks");
            Set<String> composeNets = new TreeSet<>(nets instanceof Map<?, ?> m ? (Set<String>) m.keySet()
                    : new HashSet<>((List<String>) nets));
            composeNets.removeAll(SOLO_COMPOSE_NETS);
            assertThat(new TreeSet<>((List<String>) c.get("networks"))).as("redes de %s", name)
                    .isEqualTo(composeNets);

            String image = String.valueOf(s.get("image"));
            assertThat(image).as("imagen de %s", name).startsWith(String.valueOf(c.get("image")));
        }
    }
}
