# Fase 1 — Probing EBML quirúrgico (diseño)

Estado: pasos 1 a 5 de §9 implementados (parser EBML, modelos,
marcadores compartidos, deducción de veredicto, probing de red
con Range/OkHttp, caché local con identidad por infoHash o
moviehash e integración en selector/decorador/orquestador, con
tests JVM), pendientes de compilación y verificación en
dispositivo en la máquina de Jose (paso 6). Todo el código nuevo vive en
`com.nuvio.tv.castellano`. No se toca ningún archivo original nuevo:
se reutilizan los hooks `[CASTELLANO-HOOK]` que ya existen
(decorador de `StreamRepository` y listener del reproductor).

## 1. Objetivo y no-objetivos

Objetivo: sustituir la inferencia por nombre de archivo (Capa 1) por
evidencia del contenedor Matroska/WebM en los candidatos ambiguos,
descargando decenas de KB por candidato, nunca MB de vídeo.

No-objetivos de esta fase: caché colaborativo (necesita backend),
consulta a la API de OpenSubtitles (necesita API key propia),
proxy de subtítulos (Fase 2), clasificación acústica (Fase 3),
HLS/DASH (manifiestos; fase aparte) y salto automático de fuente
(requiere engancharse al fallback del reproductor, código original).

## 2. Cuándo se puede probar y cuándo no

Un `Stream` solo es probable si tiene URL HTTP(S) directa
(`getStreamUrl()`) en el momento de listar. Quedan fuera, sin
penalizar su puntuación:

- Torrents sin resolver (`infoHash` sin URL) y `clientResolve`
  debrid aún sin resolver: la URL final no existe todavía.
- Usenet (`isUsenet()`), YouTube, externos, HLS (`.m3u8`) y DASH
  (`.mpd`).
- Contenedores que no sean Matroska/WebM según `behaviorHints.filename`
  o la URL (`.mkv`, `.webm`; si no hay pista de extensión, se intenta
  y la cabecera EBML decide).

Consecuencia práctica: el probing beneficia sobre todo a enlaces ya
resueltos por el addon/debrid. Para el resto, el resultado se cachea
por identidad del archivo (ver §6) y se aprovecha en visitas
posteriores cuando la URL ya venga resuelta.

## 3. Flujo de red (presupuesto estricto)

Por candidato: máximo 4 peticiones Range, máximo 512 KB en total,
timeout total 4 s, semáforo global de 2 probes concurrentes y 1 por
host. Solo se prueban los Top-3 candidatos ambiguos ya cacheados en
debrid (`debridCacheStatus == CACHED` o `isDirectDebrid()`) tras la
ordenación por metadatos. En cuanto uno confirma castellano, se
cancelan los demás.

1. `Range: bytes=0-65535` (64 KB). Sirve para tres cosas: cabecera
   EBML, `SeekHead` y, si hace falta, la primera mitad del moviehash.
   De `Content-Range` se obtiene el tamaño total del archivo.
2. Si `SeekHead` localiza `Tracks` (y `Tags`) fuera de esa ventana,
   una petición Range exacta a ese offset con el tamaño declarado
   del elemento (con tope; `Tracks`/`Tags` patológicos se truncan y
   el resultado es no concluyente).
3. Sin `SeekHead`: se recorren los elementos de primer nivel dentro
   de la primera ventana saltando `Void`/`CRC-32`/`Cluster`. Si
   `Tracks` no aparece, un último intento con la ventana final del
   archivo (últimos 256 KB) buscando un `Tracks` que parsee de forma
   válida; si no, no concluyente. Nunca se descarga el Cluster.
4. Solo si falta `infoHash` y se quiere clave de caché por
   moviehash: `Range` de los últimos 64 KB.

Salvaguardas: si el servidor ignora Range y responde 200, se leen
como máximo los bytes pedidos y se cancela el cuerpo. Se reenvían
`behaviorHints.proxyHeaders.request` (sin `Range`, que ponemos
nosotros). Cualquier error, timeout o formato inesperado produce
`NO_CONCLUYENTE`, jamás una excepción hacia la UI ni un bloqueo de
la reproducción.

## 4. Parser EBML (Kotlin puro, sin Android)

Archivos nuevos propuestos, todos en el paquete `castellano`:

| Archivo | Responsabilidad |
|---|---|
| `ebml/EbmlReader.kt` | Lectura de IDs y tamaños vint, elementos con tamaño desconocido (Segment), primitivas uint/string/float sobre `ByteArray`. Sin dependencias. |
| `ebml/MatroskaProbeParser.kt` | De una ventana de bytes + fetcher de rangos al inventario de pistas: cabecera, Segment, SeekHead, Tracks, Tags. |
| `ProbingCastellano.kt` | Orquesta red: selección de candidatos, semáforos, timeouts, cancelación. Interfaz `RangeFetcher` inyectable para tests. |
| `VeredictoContenedor.kt` | Modelos `PistaContenedor` y `VeredictoContenedor` + deducción del veredicto. |
| `CacheVeredictos.kt` | Caché local persistente por identidad de archivo. |
| `MovieHash.kt` | Huella OpenSubtitles (64 KB + 64 KB) reutilizando la ventana inicial. |

Elementos que se leen (IDs Matroska/RFC 9559):

- `SeekHead 0x114D9B74` → `Seek 0x4DBB`, `SeekID 0x53AB`,
  `SeekPosition 0x53AC` (relativa al inicio de datos del Segment).
- `Tracks 0x1654AE6B` → `TrackEntry 0xAE`: `TrackNumber 0xD7`,
  `TrackUID 0x73C5`, `TrackType 0x83` (2 = audio, 17 = subtítulos),
  `FlagDefault 0x88`, `FlagForced 0x55AA`, `FlagOriginal 0x55AE`,
  `FlagCommentary 0x55AF`, `Name 0x536E`, `Language 0x22B59C`,
  `LanguageBCP47 0x22B59D`, `CodecID 0x86`,
  `Audio 0xE1` → `Channels 0x9F`.
- `Tags 0x1254C367` (opcional, solo si está localizado y es
  pequeño): `SimpleTag` nombre/valor por pista, como señal auxiliar.

Reglas normativas que el parser debe respetar:

- Si una pista trae `LanguageBCP47`, manda sobre `Language`
  (RFC 9559): `es-ES` confirma, `es-419`/`es-MX`/… es latino aunque
  `Language` diga `spa`.
- Una pista con `FlagCommentary = 1` no cuenta como evidencia de
  audio principal, ni a favor ni en contra.
- `Segment` suele venir con tamaño desconocido (vint todo a 1):
  hay que soportarlo, igual que elementos truncados al final de la
  ventana.

## 5. Veredicto y puntuación

```kotlin
enum class VeredictoContenedor {
    CASTELLANO_CONFIRMADO,   // es-ES, o nombre Castellano en pista spa
    DUAL_CON_CASTELLANO,     // castellano + latino en el mismo archivo
    ESPANOL_DEDUCIDO,        // ≥2 spa, una latina explícita, otra no
    ESPANOL_AMBIGUO,         // spa/es sin más señales
    SOLO_LATINO,             // español solo latino (BCP47 o nombre)
    SIN_ESPANOL,             // ninguna pista de audio en español
    NO_CONCLUYENTE           // red, formato o presupuesto
}
```

Integración con `SelectorBalooTV` (cambios solo dentro del paquete):
el selector acepta un mapa opcional de veredictos por `stableKey()`
del stream. El veredicto manda sobre la clasificación por nombre:

- `CASTELLANO_CONFIRMADO` / `DUAL_CON_CASTELLANO`: banda de
  confirmado + bonus de contenedor (+30 000) para quedar por encima
  de un confirmado solo por metadatos.
- `ESPANOL_DEDUCIDO`: banda de deducido + bonus menor (+15 000).
- `ESPANOL_AMBIGUO`: se mantiene ambiguo, +10 000 sobre un ambiguo
  sin probar (hay español seguro, dialecto no).
- `SOLO_LATINO` / `SIN_ESPANOL`: descartado en `SOLO_CASTELLANO`
  aunque el nombre diga "Castellano" — el contenedor gana al
  nombre. En `PREFERIR_CASTELLANO` cae al fondo sin desaparecer.
- `NO_CONCLUYENTE`: puntuación actual por metadatos, sin cambios.

La deducción dual reutiliza la lógica que hoy vive en
`CastellanoTrackOrchestrator`/`AudioCastellano`, extrayendo los
marcadores de nombre (latino/castellano) a funciones puras sobre
`String` para compartirlas entre `Format` de Media3 y
`PistaContenedor`.

## 6. Caché local e identidad del archivo

Clave, en orden de preferencia:

1. `infoHash:fileIdx:videoSize` (`getEffectiveInfoHash()`,
   `getEffectiveFileIdx()`, `behaviorHints.videoSize` o
   `debridCacheStatus.cachedSize`).
2. `moviehash:videoSize` si no hay infoHash (la huella se calcula
   con las ventanas ya descargadas; `behaviorHints.videoHash`, si
   viene, se usa tal cual).
3. Sin identidad fiable: no se cachea. La URL nunca es clave
   (los enlaces debrid caducan y llevan firma).

Persistencia sin dependencias nuevas: archivo JSON en `filesDir`
con tope de entradas (p. ej. 2 000, LRU por fecha) guardando
veredicto, inventario compacto de pistas y fecha. El decorador
recibe `@ApplicationContext` por Hilt — cambio dentro de la clase
del paquete, sin tocar archivos originales. La caché colaborativa
queda fuera: compartir veredictos entre instalaciones necesita
backend, consenso y pensar la privacidad; el formato local se
diseña para poder subirlo tal cual si algún día se hace.

## 7. Integración en el flujo actual (sin tocar el original)

`CastellanoStreamRepositoryDecorator` hoy transforma el `Flow` de
forma síncrona. El probing es asíncrono, así que:

1. Primera emisión inmediata con la ordenación por metadatos +
   veredictos ya en caché (sin esperar a la red).
2. En segundo plano, probing especulativo de los Top-3 ambiguos
   probables. Los resultados se guardan en caché.
3. Re-emisión solo si un veredicto fuerte cambia el primer puesto
   (p. ej. el Top-1 resulta `SOLO_LATINO` y otro confirma
   castellano). Reordenar la lista bajo el dedo del usuario por
   cambios menores es peor que no reordenar; el resto de resultados
   se aplica en la siguiente visita gracias a la caché.

En el reproductor, `CastellanoTrackOrchestrator` gana dos cosas
dentro del paquete: excluir pistas con `ROLE_FLAG_COMMENTARY` /
`ROLE_FLAG_DESCRIBES_VIDEO` (hoy no se comprueba) y preferir
`es-ES` explícito. Queda fuera de esta fase corregir el modo
hardcodeado `PREFERIR_CASTELLANO` del hook: eso exige tocar una
línea original y merece su propio cambio consciente.

## 8. Tests (hoy no hay ninguno del paquete)

En `app/src/test/java/com/nuvio/tv/castellano/`, JVM puros:

- Constructor de fixtures EBML en el propio test (sin binarios en
  el repo): SeekHead con Tracks al final, Segment de tamaño
  desconocido, BCP47 que contradice a `Language`, pista de
  comentarios `spa`, ventana truncada, vint inválidos.
- Veredictos: dual, deducido, solo latino con nombre "Castellano",
  ambiguo, sin español.
- `RangeFetcher` falso: servidor que ignora Range, timeout,
  `Content-Range` ausente, presupuesto de bytes respetado.
- Moviehash contra un vector conocido y clave de caché.

## 9. Orden de implementación

1. `EbmlReader` + parser + tests con fixtures. (Sin red.)
2. `VeredictoContenedor` + deducción + tests.
3. `ProbingCastellano` con `RangeFetcher` OkHttp (ya es dependencia
   del proyecto) + tests con fetcher falso.
4. Caché local + claves de identidad.
5. Integración en decorador y selector (re-emisión solo por cambio
   de Top-1) y exclusión de comentarios en el orquestador.
6. Verificación en dispositivo con enlaces reales: medir bytes y
   tiempo por candidato y tasa de `NO_CONCLUYENTE`.

## 10. Decisiones tomadas (2026-12-12)

- **Re-emisión:** solo si un veredicto fuerte cambia el Top-1 y
  dentro de una ventana corta tras cargar la lista; pasado ese
  margen, los resultados se aplican desde caché en la siguiente
  visita. Nunca reordenar por ajustes menores de puntuación.
- **Candidatos:** Top-3. Subir a Top-5 solo si los datos reales
  muestran que el castellano confirmado suele quedar más abajo.
- **Moviehash:** solo cuando falta infoHash. Si el addon ya trae
  `behaviorHints.videoHash`, se guarda sin coste; el cálculo
  sistemático se activará con un flag si algún día existe la
  caché colaborativa.
