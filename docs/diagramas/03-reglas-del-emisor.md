# 03 — Reglas del emisor (orden exacto, igual al modelo Lean)

`AuthorizationEngine` en Java y `Switch.Authorizer.decide`/`authorize` en Lean siguen este mismo árbol;
`LeanModelProperties` verifica que coincidan en secuencias aleatorias. Antes de llegar acá, `AuthorizationMessages.fromProto`
rechaza en la frontera (INVALID_ARGUMENT) una clave de idempotencia mal formada, un RRN o una terminal con caracteres
no imprimibles. El advice de STIP (0120) y el crédito de un depósito QR tienen sus propias reglas (`advise`, `credit`).

```mermaid
flowchart TD
    A([AuthorizationRequest]) --> K{"Clave ya procesada?"}
    K -- "si, misma huella" --> ORIG["Respuesta original<br/>sin efecto"]
    K -- "si, otra huella" --> R94["94 sin efecto<br/>no se registra"]
    K -- no --> D{"Deposito?"}
    D -- si --> R12["12: el dinero entra solo<br/>verificado (credit, M3)"]
    D -- no --> M{"Importe > 0<br/>o consulta?"}
    M -- no --> R13[13]
    M -- si --> C{"Token con tarjeta<br/>y cuenta de cliente?"}
    C -- no --> R14[14]
    C -- si --> B{"Activa y misma<br/>moneda?"}
    B -- no --> R57[57]
    B -- si --> P{"Tarjeta con PVV?"}
    P -- si --> PB{"PIN bloqueado?"}
    PB -- si --> R75[75]
    PB -- no --> PV{"PIN correcto?<br/>(vault, CDE)"}
    PV -- "no" --> R55["55 (o 75 al llegar<br/>al maximo de intentos)"]
    PV -- "vault no responde" --> R96["96: nunca se aprueba<br/>sin verificar"]
    PV -- si --> Q
    P -- no --> Q{"Consulta de saldo?"}
    Q -- si --> R00Q["00 + saldo<br/>sin journal"]
    Q -- no --> L{"Usado hoy + importe<br/>> limite diario?<br/>(sin desbordar)"}
    L -- si --> R61[61]
    L -- no --> F{"Disponible + sobregiro<br/>< importe?"}
    F -- si --> R51[51]
    F -- no --> OK["00 + autorizacion<br/>journal HOLD: cliente -x, SYS-HOLDS +x<br/>hold + outbox HoldPlaced"]
    R12 & R13 & R14 & R57 & R75 & R55 & R96 & R00Q & R61 & R51 & OK --> SAVE[("processed_message<br/>guarda la respuesta")]
```
