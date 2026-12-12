# Fase 3 — Verificación acústica durante la reproducción (diseño)

Estado: diseño, sin implementar. Es la fase con más incertidumbre:
a diferencia de las Fases 1 y 2, aquí el componente central —un
clasificador dialectal es-ES frente a es-419— **no existe como
modelo listo para descargar**. Hay que entrenarlo y validarlo, o
sustituirlo por transcripción. Por eso el diseño empieza con una
puerta de decisión basada en datos de las fases anteriores.

## 1. Puerta previa: ¿hace falta?

La Fase 3 solo se construye si las mediciones en dispositivo de
las Fases 1 y 2 muestran un problema real: una fracción relevante
de reproducciones que empiezan con audio ambiguo o probable y
resultan latinas. Si el contenedor y los subtítulos resuelven casi
todo, la Fase 3 es peso muerto en TVs de 2 GB y no se hace.

## 2. Qué se puede reutilizar ya

- **sherpa-onnx ya es dependencia del proyecto** (sincronización de
  subtítulos por ASR): AAR descargado en build con SHA fijado. Su
  API incluye VAD (Silero) y extractor de embeddings de hablante
  (ECAPA-TDNN). No hace falta añadir ONNX Runtime aparte.
- **Patrón de descarga de modelos**: el modelo ASR inglés (74 MB)
  se descarga solo si el usuario lo pide en Ajustes, con tamaño y
  SHA-256 fijados por archivo. La Fase 3 sigue ese patrón: nunca
  descargar durante la reproducción.
- `CastellanoAcousticPipeline` existe pero es un esqueleto con
  VAD y clasificador NoOp, y con defectos que hay que corregir
  (ver §5). Se reescribe, no se conecta tal cual.

## 3. El clasificador: dos rutas

### Ruta A — Embeddings + cabeza logística (recomendada)

Embedding ECAPA de 20-30 s de voz (vía sherpa-onnx) y una cabeza
logística binaria es-ES / es-419 entrenada fuera de la app y
empaquetada (kilobytes). El modelo ECAPA se descarga bajo demanda
como el ASR.

- Datos de entrenamiento: Common Voice con variantes es-ES,
  es-MX, es-AR, etc., más —imprescindible— un conjunto de doblaje
  real etiquetado a mano, porque el doblaje no suena a Common
  Voice: actores neutros, mezcla con música y efectos, compresión.
- La señal fonética clave es aprendible: distinción /θ/ frente a
  seseo, además de prosodia e entonación.
- Riesgo principal: el embedding de hablante captura identidad y
  canal, no solo dialecto; sin datos de doblaje variados, el
  clasificador aprende estudios o actores concretos.

### Ruta B — Transcripción + analizador léxico

Modelo ASR en español (zipformer int8 vía sherpa-onnx, decenas de
MB) transcribe 30-60 s de diálogo y `SubtituloForenseAnalyzer`
puntúa la transcripción: `vosotros` y desinencias sobreviven bien
a los errores de ASR.

- Ventaja: reutiliza el analizador de la Fase 2 y es interpretable.
- Desventaja: modelo grande, más cómputo en TV modesta, y el
  diálogo transcrito en 30 s puede no contener ningún marcador
  morfológico aunque sea castellano.

Recomendación: Ruta A, con la B como contraste offline durante la
validación. En ambos casos, **modo sombra primero**: capturar,
clasificar y registrar sin actuar, hasta medir acierto real sobre
doblaje.

## 4. Cuándo actúa

Solo durante la reproducción y solo si el veredicto de la fuente
es `ESPANOL_AMBIGUO`, `LATINO_PROBABLE_SUBTITULOS` o no hay
veredicto con metadatos ambiguos. Nunca sobre un confirmado,
dual o deducido: si el contenedor ya sabe, no se gasta CPU.

Límites duros:

- Una sola evaluación por reproducción: 20-30 s de voz activa
  según VAD, o se abandona a los 90 s de reloj.
- Inferencia en un hilo, sesión liberada al terminar.
- Solo con el ajuste de Fase 3 activado por el usuario y modelo
  descargado. Sin modelo, no hay Fase 3 y no pasa nada.

## 5. Captura PCM: lo que hay que corregir del esqueleto

- **Passthrough**: con Atmos/DTS en passthrough no hay PCM que
  capturar. La Fase 3 simplemente no actúa; jamás se fuerza
  decodificación PCM perdiendo Atmos por clasificar un dialecto.
- **Canal central**: en 5.1 el diálogo va en el canal central. El
  esqueleto toma el primer canal (izquierdo) y perdería la voz.
  Mezcla ponderada con peso al central.
- **Remuestreo**: el esqueleto diezma por pasos sin filtrar
  (aliasing). Filtro FIR sencillo antes de bajar a 16 kHz.
- **Codificación**: comprobar PCM16; cualquier otra cosa, fuera.
- **Ciclo de vida**: buffer en memoria de tamaño fijo, sin tocar
  disco, liberado al parar; nada de PCM sale del dispositivo.
- **Hook en código original**: registrar el `TeeAudioProcessor`
  junto al `gainAudioProcessor` existente exige tocar una línea
  de `PlayerRuntimeControllerInitialization` —un hook
  `[CASTELLANO-HOOK]` consciente y mínimo, a aprobar por Jose—.
  Es el único toque original nuevo de las tres fases.

## 6. Qué hace con el resultado

Política conservadora, en este orden:

1. **Latino con confianza ≥ 0,90 y otra pista `spa` en el mismo
   archivo**: conmutar de pista y avisar con un toast breve.
2. **Latino con confianza alta sin alternativa**: no saltar de
   fuente automáticamente en la primera versión —el salto exige
   preservar posición y tocar lógica original de fallback—.
   Se guarda el veredicto en caché para la próxima visita y,
   opcionalmente, toast informativo sin acción.
3. **Castellano con confianza alta**: subir el veredicto en caché
   a probable acústico.
4. **Confianza baja**: no hacer nada y no cachear nada.

Veredictos nuevos `CASTELLANO_PROBABLE_ACUSTICO` /
`LATINO_PROBABLE_ACUSTICO` con las mismas bandas 90k/10k del
proxy de subtítulos —o generalizar los nombres a `*_PROBABLE` con
caché v3 si para entonces compensa—. El acústico nunca descarta
por sí solo, igual que el proxy.

## 7. Validación antes de actuar

1. Conjunto de evaluación de doblaje real etiquetado a mano
   (objetivo: 50 títulos, mitad es-ES y mitad latinos, varios
   estudios y épocas). Métrica: acierto a cobertura, no acierto
   bruto; se prefiere opinar poco y bien.
2. Modo sombra en la tele de Jose: registrar predicción y
   confianza sin conmutar, contrastar con escucha manual.
3. Solo con acierto ≥ 90 % en las opiniones de alta confianza se
   activa la conmutación de pista.

## 8. Orden de implementación si se aprueba

1. Captura PCM corregida + VAD Silero vía sherpa-onnx, modo sombra.
2. Extracción de embeddings y registro para construir dataset.
3. Entrenamiento y evaluación offline de la cabeza logística.
4. Descarga opt-in del modelo siguiendo el patrón del ASR.
5. Política de decisión: conmutación entre pistas y caché.
6. Salto de fuente solo si los datos lo piden y Jose aprueba el
   toque en código original.

## 9. Decisiones abiertas para Jose

- ¿Ruta A (embeddings) o Ruta B (transcripción)?
- ¿Conmutación automática de pista con confianza alta, o solo
  aviso y caché?
- ¿Tamaño de descarga aceptable para el modelo?
- ¿Se espera a tener métricas de Fases 1 y 2 antes de empezar,
  como propone la puerta previa?
