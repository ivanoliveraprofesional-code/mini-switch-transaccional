# 05 — Verificación: teoremas Lean ↔ tests Java

Cada invariante se ataca desde tres lados: prueba formal sobre el modelo, test basado en modelo que compara el
modelo con Java, y la defensa en la base y el código real, más los tests de punta a punta. Todo corre en
`scripts/pipeline.sh` (ADR 0028): `lean` (`lake build` + `#print axioms` sin `sorryAx`), `tests` (Java == Lean con
`-Dlean.model.required=true`) y el resto de las etapas (Sonar, Semgrep, Trivy, Jazzer, ZAP activo). Diseño objetivo:
pestaña 2 del `.drawio`.

```mermaid
flowchart LR
    subgraph LEAN["formal/ (Lean 4, sin Mathlib) - 26 teoremas principales auditados, sin sorry"]
        T1["1 ledger_always_balanced<br/>(autorizacion, reverso, advice,<br/>credito y captura)"]
        T2["2 authorize/reverse/advise/<br/>credit/capture_idempotent"]
        T3["3 reversal_before_original<br/>3b reversal_restores_balances<br/>advice_then_late_original_no_double_debit"]
        T4["4 QR: token_consumed_at_most_once,<br/>exactly_one_final, every_session_closes"]
        T5["cadena de hash: anchored_chains_equal,<br/>tamper_detected"]
        T6["available_never_negative<br/>(disponible + exposicion STIP)"]
        T7["7 invalid_mac_no_effect<br/>pin_blocked_no_money"]
        T8["captura (M5): capture_never_changes_clients,<br/>reverse_without_hold_no_money"]
        T9["9 Terminal: revoked_is_final,<br/>revoked_no_money_forever,<br/>quarantined_no_money_until_release"]
        EXE["switch-model.exe<br/>OPEN FUND AUTH REV ADV CRED CAP QR TERM"]
    end
    subgraph JAVA["Java"]
        LMP["LeanModelProperties<br/>secuencias aleatorias con reversos,<br/>STIP, credito y captura"]
        QLMP["QrLeanModelProperties"]
        TLMP["TerminalLeanModelProperties"]
        ENG["AuthorizationEngine"]
        QSM["QrStateMachine"]
        TST["TerminalStatus"]
        IT["JdbcIssuerStoreIT<br/>Postgres 17 real"]
        MPT["MessageProcessorTest<br/>+ MessageProcessorFuzzTest (Jazzer)"]
        CUAR["IsoTcpServerCuarentenaTest"]
        E2E["SwitchEndToEndIT, QrEndToEndIT,<br/>ClearingEndToEndIT,<br/>TerminalAislamientoEndToEndIT, TlsDatosIT"]
    end
    EXE -- "mismas ops por stdin" --> LMP
    EXE --> QLMP
    EXE --> TLMP
    LMP -- "mismas respuestas, saldos,<br/>holds y suma" --> ENG
    QLMP --> QSM
    TLMP --> TST
    T1 -.-> IT
    T2 -.-> IT
    T3 -.-> E2E
    T4 -.-> QLMP
    T5 -.-> IT
    T6 -.-> IT
    T7 -.-> MPT
    T8 -.-> E2E
    T9 -.-> CUAR
    T9 -.-> E2E
```

Numeración: la de las specs (1 balance, 2 idempotencia, 3 reverso antes de la original, 4 QR, 7 MAC, 9 terminal).
Los 48 teoremas del modelo incluyen lemas intermedios; `formal/Switch.lean` audita con `#print axioms` los 26
principales (los de la figura y sus variantes). Lo que Lean no ve lo cubren el fuzzing guiado por cobertura del 8583
(su corpus corre como regresión en cada `verify`), las propiedades de robustez del gRPC y el escaneo activo de ZAP.
