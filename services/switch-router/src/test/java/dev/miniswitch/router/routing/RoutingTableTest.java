package dev.miniswitch.router.routing;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoutingTableTest {

    @Test
    void ganaElPrefijoMasLargo() {
        RoutingTable t = new RoutingTable("v1", List.of(
                new RoutingTable.Route("4", "visa-generico"),
                new RoutingTable.Route("411111", "issuer-a"),
                new RoutingTable.Route("41111122", "issuer-b")));
        assertThat(t.resolve("4111112200001112")).contains("issuer-b");
        assertThat(t.resolve("4111110000001112")).contains("issuer-a");
        assertThat(t.resolve("4000000000000002")).contains("visa-generico");
        assertThat(t.resolve("5500000000000004")).isEmpty();
    }

    @Test
    void prefijosDuplicadosSonUnErrorDeConfiguracion() {
        assertThatThrownBy(() -> new RoutingTable("v1", List.of(
                new RoutingTable.Route("411111", "a"), new RoutingTable.Route("411111", "b"))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
