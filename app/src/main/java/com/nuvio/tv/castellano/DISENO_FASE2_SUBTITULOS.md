# Fase 2 — Proxy de subtítulos incrustados (diseño)

Estado: diseño, sin implementar. Todo el código nuevo vive en
`com.nuvio.tv.castellano`. Se apoya en la Fase 1: parser EBML,
`FuenteRangos`, probing con presupuesto, caché de veredictos y
selector por bandas.

## 1. Objetivo y principio rector

Cuando el veredicto de la Fase 1 es `ESPANOL_AMBIGUO` —hay audio
`spa` pero nada dice el dialecto—, muestrear el diálogo de las
pistas de subtítulos en español del mismo archivo y puntuar si
parece peninsular o latinoamericano: `vosotros` y desinencias
`-áis/-éis` frente a voseo, `ustedes` sistemático y léxico
diferencial.

Principio rector, heredado del documento de referencia: la
correlación entre subtítulos y audio **no está validada
empíricamente** y los remuxes híbridos existen (vídeo y subtítulos
de un país, audio de otro). Por tanto el proxy produce veredictos
*probables*, nunca confirmados, y **nunca descarta por sí solo**:
un probable latino se hunde en la lista, pero si es la única
fuente sigue estando ahí.

No-objetivos: OCR de PGS (sub-fase 2B, ver §7), subtítulos
externos de addons (otra fuente, otra fiabilidad), clasificación
acústica (Fase 3).

## 2. Cuándo se ejecuta

Solo si se cumplen todas:

- El probing de Fase 1 devolvió `ESPANOL_AMBIGUO`.
- El inventario trae al menos una pista de subtítulos en español
  (`spa`/`es*`, sin ser de comentarios) con códec de texto:
  `S_TEXT/UTF8`, `S_TEXT/ASS`, `S_TEXT/SSA` o `S_TEXT/ASCII`.
- Queda presupuesto: la Fase 2 tiene su propio sub-presupuesto de
  **6 peticiones y 768 KB adicionales** y 3 s extra, contados
  aparte del de la Fase 1. Las peticiones cubren Cues (cabecera +
  elemento), hasta 3 Clusters de diálogo y 1 de créditos, con
  parada anticipada si la muestra ya basta; el tope que protege la
  cuota debrid es el de bytes. Si se agota, el veredicto se queda
  en `ESPANOL_AMBIGUO`.

Si hay varias pistas de subtítulos en español, se muestrea la que
no sea forzada (`FlagForced = 0`): los forzados solo traducen
carteles y no dan diálogo suficiente. Si todas son forzadas, no
hay proxy.

## 3. Cómo llegar al diálogo sin descargar la película

Los subtítulos viven en bloques dentro de los Cluster, repartidos
por todo el archivo. La vía es el índice **Cues**:

1. El parser de Fase 1 ya localiza elementos por SeekHead; se
   amplía para devolver también las entradas Seek, el offset de
   datos del Segment y la duración (`Info`: `TimestampScale
   0x2AD7B1`, `Duration 0x4489`). Sin SeekHead o sin Cues, no hay
   Fase 2 para ese archivo.
2. De Cues (`0x1C53BB6B`) se leen los `CuePoint 0xBB` con su
   `CueTime 0xB3` y `CueTrackPositions 0xB7` (`CueTrack 0xF7`,
   `CueClusterPosition 0xF1`, `CueRelativePosition 0xF0`). Si el
   elemento Cues supera 256 KB, no se baja entero: se leen
   ventanas en torno al 35 %, 50 % y 65 % de su tamaño y se
   resincroniza buscando `CuePoint` válidos.
3. Se eligen los puntos de muestreo al **35 %, 50 % y 65 % de la
   duración** —diálogo central, lejos de cabeceras y créditos— y
   uno final para buscar créditos de estudio de doblaje.
4. En cada punto se lee una ventana de 256 KB desde el Cluster
   indicado y se recorren sus bloques saltando payloads por tamaño,
   sin descargar vídeo: `SimpleBlock 0xA3` y `BlockGroup 0xA0` >
   `Block 0xA1`, con cabecera de bloque (número de pista vint,
   timecode int16, flags y lacing Xiph/EBML/fijo). Solo se
   extraen los frames de la pista de subtítulos elegida.
5. Objetivo de muestra: **≥40 líneas o ≥4.000 caracteres** de
   diálogo entre los tres puntos. Con menos, el proxy no opina.

Decodificación por códec:

- `S_TEXT/UTF8` / `S_TEXT/ASCII`: payload tal cual, con caída a
  Windows-1252 si el UTF-8 viene roto (pistas antiguas).
- `S_TEXT/ASS` / `S_TEXT/SSA`: el payload es la línea de diálogo
  con campos separados por comas; el texto es lo que sigue a la
  octava coma. Se limpian etiquetas de override `{...}` y `\N`.
- Pistas comprimidas con zlib (`ContentEncodings` en el
  TrackEntry): el parser de Fase 1 debe exponer el flag de
  compresión por pista y aquí se infla con `Inflater`. Sin ese
  flag, una pista comprimida se salta.

## 4. Puntuación del diálogo

`SubtituloForenseAnalyzer` ya existe pero está huérfano y su
puntuación es ingenua. Se reescribe con dos pasadas —una con
acentos para morfología verbal, otra normalizada para léxico— y
devuelve puntuación y evidencia, no solo un enum:

```kotlin
data class ResultadoProxySubtitulos(
    val puntuacion: Int,        // >0 peninsular, <0 latino
    val lineasAnalizadas: Int,
    val marcadoresPeninsulares: Int,
    val marcadoresLatinos: Int,
)
```

Marcadores fuertes peninsulares: `vosotros/vosotras/vuestro`,
verbos en `-áis/-éis/-ís/-asteis`, `os` + verbo, `vale`, `tío/tía`
vocativo, `joder`, `hostia`, `gilipollas`, `ordenador`, `móvil`,
`coche`, `curro`, y créditos de estudios españoles (Tecnison,
Soundub, SDI Media Spain, Deluxe Spain) en la muestra final.

Marcadores fuertes latinos: voseo (`tenés`, `querés`, `mirá`,
`decime`, `vení`), `wey/güey`, `boludo`, `chamba`, `celular`,
`computadora`, `platicar`, `ahorita`, `no manches`, `carro` en
contexto de vehículo, y créditos de estudios mexicanos.

Fuera de la puntuación, por ambiguos: `ustedes` a secas (también
es formal peninsular; solo suma si nunca aparece `vosotros` en
una muestra larga), `pasta`, `piso`, `che` suelto.

Umbral para opinar: puntuación absoluta ≥ 12 y ventaja de al
menos 3:1 sobre el bando contrario. Por debajo, el veredicto se
queda en `ESPANOL_AMBIGUO`.

## 5. Integración con veredicto, selector y caché

Dos valores nuevos en `VeredictoContenedor`:

- `CASTELLANO_PROBABLE_SUBTITULOS`: banda de 90.000 en el
  selector —sobre el ambiguo de contenedor (60.000) y el
  confirmado por nombre (100.000) queda por debajo: es probable,
  no confirmado—.
- `LATINO_PROBABLE_SUBTITULOS`: banda de 10.000. En Solo
  Castellano se queda en la lista pero al fondo; en Preferir,
  igual. Nunca desaparece solo por el proxy.

`ProbingCastellano` encadena la Fase 2 tras un `ESPANOL_AMBIGUO`,
reutilizando la misma `FuenteRangos` y su caché de ventanas, con
el sub-presupuesto de §2. `ResultadoProbing` gana el
`ResultadoProxySubtitulos` para poder medir en dispositivo.

La caché sube a `VERSION_CACHE = 2` y guarda el resultado del
proxy junto al veredicto final, para no remuestrear el mismo
archivo en cada visita.

## 6. Archivos y orden de implementación

| Archivo | Responsabilidad |
|---|---|
| `ebml/MatroskaCuesParser.kt` | Cues, Info/duración y extracción de bloques de una pista en una ventana de Cluster. |
| `subtitulos/MuestreadorSubtitulos.kt` | Elegir pista, puntos de muestreo y presupuesto; devolver líneas. |
| `SubtituloForenseAnalyzer.kt` | Reescritura: puntuación con evidencia y umbrales. |
| `VeredictoContenedor.kt` | Dos valores probables nuevos. |
| `SelectorBalooTV.kt` | Bandas 90.000 / 10.000 y permanencia en lista. |
| `ProbingCastellano.kt` | Encadenar Fase 2 tras ambiguo con sub-presupuesto. |
| `CacheVeredictos.kt` | Versión 2 con resultado del proxy. |

Orden: (1) cues y bloques con fixtures, (2) muestreador con
fuente falsa, (3) analizador con corpus de líneas, (4) veredictos
y bandas, (5) encadenado en probing y caché, (6) medición en
dispositivo: cuántos ambiguos resuelve el proxy y con qué
acierto frente a escucha manual.

Tests: fixtures EBML con Cues + Cluster + SimpleBlock con lacing,
ASS con campos, pista zlib, corpus peninsular/latino/neutro/
formal con `ustedes`, y bandas del selector.

## 7. Sub-fase 2B: PGS, solo si los datos la piden

Los remuxes Blu-ray traen subtítulos gráficos `S_HDMV/PGS`, sin
texto que muestrear. La vía sería reconstruir 5-10 fotogramas y
OCR ligero (ML Kit si el firmware lo trae, o Tesseract
`tessdata_fast/spa`), más la heurística de forzados por conteo de
imágenes. Es la parte más pesada y con más riesgo en TVs de 2 GB,
así que se decide con datos de la 2A: si la mayoría de ambiguos
que quedan son remuxes PGS, se hace; si son WEB-DL con SRT/ASS,
no hace falta.

## 8. Decisiones abiertas para Jose

- ¿Probable latino se hunde pero se queda, como propone el
  diseño, o en Solo Castellano debería desaparecer?
- ¿Sub-presupuesto de 6 peticiones / 768 KB / 3 s, o más
  conservador?
- ¿PGS fuera de la Fase 2 hasta ver datos, o entra desde el
  principio?
