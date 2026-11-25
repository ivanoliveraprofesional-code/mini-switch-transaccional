# 03 — Reglas del emisor (orden exacto, igual al modelo Lean)

`AuthorizationEngine` en Java y `Switch.Authorizer.decide`/`authorize` en Lean siguen este mismo árbol;
`LeanModelProperties` verifica que coincidan en secuencias aleatorias.

```mermaid
flowchart TD
    A([AuthorizationRequest]) --> K{"Clave ya procesada?"}
    K -- "si, misma huella" --> ORIG["Respuesta original<br/>sin efecto"]
    K -- "si, otra huella" --> R94["94 sin efecto<br/>no se registra"]
    K -- no --> M{"Importe > 0<br/>o consulta?"}
    M -- no --> R13[13]
    M -- si --> C{"Token con tarjeta<br/>y cuenta de cliente?"}
    C -- no --> R14[14]
    C -- si --> B{"Activa y misma<br/>moneda?"}
    B -- no --> R57[57]
    B -- si --> Q{"Consulta de saldo?"}
    Q -- si --> R00Q["00 + saldo<br/>sin journal"]
    Q -- no --> L{"Usado hoy + importe<br/>> limite diario?"}
    L -- si --> R61[61]
    L -- no --> F{"Disponible + sobregiro<br/>< importe?"}
    F -- si --> R51[51]
    F -- no --> OK["00 + autorizacion<br/>journal HOLD: cliente -x, SYS-HOLDS +x<br/>hold + outbox HoldPlaced"]
    R13 & R14 & R57 & R00Q & R61 & R51 & OK --> SAVE[("processed_message<br/>guarda la respuesta")]
```
