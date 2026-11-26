package dev.miniswitch.qr;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** qr-service (M3): extraccion y deposito con QR de un solo uso. Spec: docs/specs/M3-qr.md. */
@SpringBootApplication
public class QrServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(QrServiceApplication.class, args);
    }
}
