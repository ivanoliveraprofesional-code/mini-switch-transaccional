package dev.miniswitch.issuer.domain;

import java.util.function.Supplier;

/** Ejecuta un bloque en una transaccion; si el bloque lanza, todo se deshace. */
@FunctionalInterface
public interface TransactionRunner {

    <T> T inTransaction(Supplier<T> work);
}
