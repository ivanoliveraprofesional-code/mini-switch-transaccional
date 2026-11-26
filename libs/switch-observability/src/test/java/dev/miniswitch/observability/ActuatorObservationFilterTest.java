package dev.miniswitch.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationPredicate;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class ActuatorObservationFilterTest {

    private final ObservationPredicate predicate =
            new SwitchObservabilityAutoConfiguration().switchIgnoreActuatorObservations();

    private static ServerRequestObservationContext request(String uri) {
        return new ServerRequestObservationContext(new MockHttpServletRequest("GET", uri),
                new MockHttpServletResponse());
    }

    @Test
    void losHealthChecksYElScrapeDePrometheusNoGeneranObservaciones() {
        assertThat(predicate.test("http.server.requests", request("/actuator/health/liveness"))).isFalse();
        assertThat(predicate.test("http.server.requests", request("/actuator/prometheus"))).isFalse();
    }

    @Test
    void lasRequestsDeNegocioYLasObservacionesPropiasSeMantienen() {
        assertThat(predicate.test("http.server.requests", request("/v1/tokens"))).isTrue();
        assertThat(predicate.test("http.server.requests", request("/v1/pin/verify"))).isTrue();
        assertThat(predicate.test("switch.gateway.message", new Observation.Context())).isTrue();
    }
}
