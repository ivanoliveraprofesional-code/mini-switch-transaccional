# ADR 0032 — Caché de tokens en el gateway para operar con el vault caído

**Estado:** Aceptado (2026-11-28). El humano decidió implementarla en M4 y delegó el diseño en el agente ("lo que te
parezca correcto como decisión mantenible a largo plazo"); el diseño la pedía en `arquitectura-punta-a-punta.md` §8. Spec: `docs/specs/M4-caos-y-carga.md`.

## Contexto
Con el token-vault caído el gateway no puede tokenizar y responde 96: ninguna tarjeta opera. El diseño pide que las
tarjetas tokenizadas recientemente se resuelvan desde una caché cifrada en memoria del gateway, con TTL corto. El
gateway está en el CDE (ve el PAN), pero una caché es una copia más de datos de tarjeta: tiene que no agregar
superficie (PCI DSS 3.4/3.5: el PAN almacenado ilegible; 3.6: gestión de claves).

## Decisión
1. **La caché no guarda el PAN.** Clave = `HMAC-SHA256(k, PAN)`, valor = token (que no pasa Luhn y no es reversible
   sin el vault). `k` son 256 bits aleatorios generados al arrancar, solo en memoria: sin `k` la caché no sirve ni
   para confirmar si un PAN está; con un reinicio la caché arranca vacía.
2. **Solo como respaldo.** Se consulta únicamente si el vault no respondió (timeout o error de conexión). Con el vault
   sano no cambia nada; cada tokenización exitosa refresca la entrada.
3. **TTL 10 minutos y tope de entradas (LRU, 100 000)**: acota la ventana y la memoria. Configurable a la baja.
4. **El PIN no se saltea**: con el vault caído el emisor tampoco puede verificar el PIN (ADR 0024) y responde 96.
   La caché solo ayuda a operaciones sin PIN.
5. Métrica `switch_gateway_token_cache_total{outcome=hit|miss|expired}` y alerta si hay hits sostenidos (el vault
   está caído y se está operando en degradado).

## Alternativas descartadas
- *Guardar el PAN cifrado* (lo que sugiere "caché cifrada"): no hace falta; el HMAC alcanza para buscar y no deja
  nada que descifrar.
- *Caché siempre activa* (también con el vault sano): bajaría latencia, pero cambia el camino normal y suma un
  estado que hay que invalidar; no es lo que pide el diseño.
- *Sin caché* (vault caído = 96 para todo): más simple, pero contradice el requisito de disponibilidad del diseño.

## Consecuencias
- Un heap dump del gateway expondría `k` y los tokens, pero no el PAN; los heap dumps ya están deshabilitados en la
  imagen (ADR 0023).
- Con el vault caído, una tarjeta nunca vista en los últimos 10 minutos sigue recibiendo 96 (falla cerrada).
