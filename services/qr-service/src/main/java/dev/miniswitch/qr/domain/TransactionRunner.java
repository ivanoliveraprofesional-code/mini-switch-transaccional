package dev.miniswitch.qr.domain;

import java.util.function.Supplier;

/** Unidad de trabajo transaccional (en Spring: TransactionTemplate; en tests: en memoria). */
public interface TransactionRunner {
    <T> T inTransaction(Supplier<T> work);
}
