package dev.miniswitch.recon;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** clearing-recon (M5): clearing diario y conciliacion tripartita. Spec: docs/specs/M5-clearing.md. */
@SpringBootApplication
public class ClearingReconApplication {

    public static void main(String[] args) {
        SpringApplication.run(ClearingReconApplication.class, args);
    }
}
