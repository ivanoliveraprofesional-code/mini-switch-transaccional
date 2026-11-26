package dev.miniswitch.simulator;

import dev.miniswitch.common.pan.Pan;

import java.time.Clock;
import java.time.ZoneId;

/**
 * Uso: {@code java -jar terminal-simulator.jar [host] [port] [terminalId] [cantidad] [importe_centavos] [stan_inicial]}
 * <br>Por defecto: localhost 8583 ATM00001 5 10000. PAN y PIN de prueba fijos (rango publico de test).
 */
public final class SimulatorMain {

    private SimulatorMain() {
    }

    public static void main(String[] args) throws Exception {
        String host = arg(args, 0, "localhost");
        int port = Integer.parseInt(arg(args, 1, "8583"));
        String terminalId = arg(args, 2, "ATM00001");
        int count = Integer.parseInt(arg(args, 3, "5"));
        long amount = Long.parseLong(arg(args, 4, "10000"));
        // Un STAN repetido en el dia con otro contenido es una colision (94): cada corrida tiene que usar STAN nuevos.
        int firstStan = Integer.parseInt(arg(args, 5, "1"));
        Pan pan = Pan.of("4111111111111111");
        try (Terminal t = new Terminal(terminalId, host, port, 30_000, firstStan,
                Clock.system(ZoneId.of("America/Argentina/Buenos_Aires")))) {
            for (int i = 0; i < count; i++) {
                Terminal.Result r = t.withdraw(pan, "1234".toCharArray(), amount, "032");
                System.out.printf("stan=%s rrn=%s tarjeta=%s rc=%s auth=%s mac=%s %d ms%n", r.stan(), r.rrn(), pan,
                        r.responseCode(), r.authId(), r.macValid() ? "ok" : "INVALIDO", r.millis());
            }
        }
    }

    private static String arg(String[] args, int i, String def) {
        return args.length > i ? args[i] : def;
    }
}
