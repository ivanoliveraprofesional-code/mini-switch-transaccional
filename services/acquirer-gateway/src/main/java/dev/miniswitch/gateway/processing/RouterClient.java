package dev.miniswitch.gateway.processing;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;

import java.time.Duration;

/** Puerto hacia el switch-router (Kafka request/reply en produccion). */
public interface RouterClient {

    AuthorizationResponse authorize(AuthorizationRequest request, Duration timeout) throws RouterTimeoutException;

    final class RouterTimeoutException extends Exception {
        public RouterTimeoutException(String message) {
            super(message);
        }
    }
}
