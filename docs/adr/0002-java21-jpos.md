# ADR 0002 — Java 21 + jPOS

**Estado:** Aceptado por el humano (2026-11-26).

## Contexto
El diseño fija Java 21 y jPOS para ISO 8583. Al fijar versiones se encontró que **jPOS 3.0.x está compilado para
Java 24** (class file version 68), incompatible con Java 21.

## Decisión
- Java 21 (LTS) + Spring Boot 3.5.16 (última 3.x, como pide el diseño). **Reemplazado por el ADR 0029: Spring Boot 4.1.**
- **jPOS 2.1.10** (bytecode Java 8). Se usa solo el empaquetado (`ISOBasePackager`, `ISOMsg`) con un packager propio
  del perfil (`docs/specs/iso8583-perfil.md`); nada del runtime Q2. Se excluyen todas sus dependencias transitivas
  (traía `bcprov-lts8on`, que duplicaría clases de BouncyCastle).
- Maven Wrapper (3.9.16) en el repo: nadie necesita Maven instalado.

## Consecuencias
- Si se quiere jPOS 3, hay que subir a Java 24+ (no es LTS) o esperar a Java 25 LTS: reevaluar en un ADR nuevo.
- El parser está cubierto por fuzzing liviano con jqwik (`IsoMessagesTest`); el fuzzing largo con Jazzer va al pipeline.
