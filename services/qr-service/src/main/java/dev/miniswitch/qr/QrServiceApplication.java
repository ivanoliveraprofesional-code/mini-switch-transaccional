package dev.miniswitch.qr;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Esqueleto de M0. Extraccion/deposito con QR de un solo uso (M3): se implementa en su milestone, a partir de su spec en docs/specs/. */
@SpringBootApplication
public class QrServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(QrServiceApplication.class, args);
    }
}
