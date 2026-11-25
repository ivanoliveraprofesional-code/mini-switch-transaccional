package dev.miniswitch.recon;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Esqueleto de M0. Clearing diario y conciliacion tri-partita (M5): se implementa en su milestone, a partir de su spec en docs/specs/. */
@SpringBootApplication
public class ClearingReconApplication {

    public static void main(String[] args) {
        SpringApplication.run(ClearingReconApplication.class, args);
    }
}
