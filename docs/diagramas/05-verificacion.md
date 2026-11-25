# 05 — Verificación: teoremas Lean ↔ tests Java

Cada invariante se ataca desde tres lados: prueba formal sobre el modelo, test basado en modelo que compara el
modelo con Java, y la defensa en la base/código real, más los tests de punta a punta. Diseño objetivo: pestaña 2 del
`.drawio`.

```mermaid
flowchart LR
    subgraph LEAN["formal/ (Lean 4, sin Mathlib) - 11 teoremas, sin sorry"]
        T1["T1 ledger_always_balanced<br/>(incluye reversos)"]
        T2["T2 authorize_idempotent<br/>T2' reverse_idempotent"]
        T3["T3 reversal_before_original<br/>T3b reversal_restores_balances"]
        T5["T5a anchored_chains_equal<br/>T5b tamper_detected"]
        T6["T6 available_never_negative<br/>(incluye reversos)"]
        T7["T7 invalid_mac_no_effect<br/>T7' reverse_invalid_mac"]
        EXE["switch-model.exe<br/>OPEN / FUND / AUTH / REV"]
    end
    subgraph JAVA["Java"]
        LMP["LeanModelProperties<br/>300 secuencias con reversos<br/>+ cobertura de efectos"]
        ENG["AuthorizationEngine<br/>authorize + reverse"]
        AET["AuthorizationEngineTest A1-A9<br/>ReversalTest R1-R7"]
        IT["JdbcIssuerStoreIT C1-C8<br/>Postgres 17 real"]
        LT["LedgerTest"]
        MPT["MessageProcessorTest G1-G5"]
        E2E["SwitchEndToEndIT<br/>Kafka + 2 Postgres reales"]
    end
    EXE -- "mismas ops por stdin" --> LMP
    LMP -- "mismas respuestas, saldos,<br/>holds y suma" --> ENG
    T1 -.-> IT
    T1 -.-> LT
    T2 -.-> AET
    T2 -.-> IT
    T3 -.-> AET
    T3 -.-> IT
    T3 -.-> E2E
    T5 -.-> IT
    T6 -.-> IT
    T7 -.-> MPT
    T7 -.-> E2E
    AET --> ENG
```
