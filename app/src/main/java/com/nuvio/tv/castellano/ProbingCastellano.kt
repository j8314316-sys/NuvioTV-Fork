package com.nuvio.tv.castellano

import com.nuvio.tv.castellano.ebml.FuenteRangos
import com.nuvio.tv.castellano.ebml.MatroskaProbeParser
import com.nuvio.tv.castellano.subtitulos.MuestreadorSubtitulos
import com.nuvio.tv.domain.model.Stream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Resultado de probar un candidato: veredicto y coste de red real. */
data class ResultadoProbing(
    val veredicto: VeredictoContenedor,
    val inventario: InventarioContenedor?,
    val peticiones: Int,
    val bytesDescargados: Int,
    /** Evidencia del proxy de subtítulos, si se llegó a analizar. */
    val resultadoProxy: ResultadoProxySubtitulos? = null,
    /**
     * Falso solo si el veredicto quedó ambiguo y el proxy no pudo
     * completar una muestra suficiente (red, Cues ausentes…): ese
     * ambiguo no se cachea, para reintentarlo en la próxima visita.
     */
    val proxyCompletado: Boolean = true,
) {
    companion object {
        val NO_CONCLUYENTE = ResultadoProbing(
            veredicto = VeredictoContenedor.NO_CONCLUYENTE,
            inventario = null,
            peticiones = 0,
            bytesDescargados = 0,
        )
    }
}

/**
 * Probing de red de la Fase 1: inspecciona el contenedor de un
 * candidato con peticiones HTTP Range y presupuesto estricto
 * (ver DISENO_FASE1_EBML.md §3).
 *
 * Nunca lanza hacia la UI ni bloquea la reproducción: cualquier
 * problema —sin URL directa, servidor que ignora Range, timeout,
 * presupuesto agotado— produce [VeredictoContenedor.NO_CONCLUYENTE].
 */
@Singleton
class ProbingCastellano private constructor(
    private val okHttpClient: OkHttpClient,
    private val parser: MatroskaProbeParser,
    private val muestreador: MuestreadorSubtitulos,
    private val timeoutMs: Long,
    private val timeoutProxyMs: Long,
    private val maxPeticiones: Int,
    private val maxBytes: Int,
) {

    @Inject
    constructor(
        @Named("addonPermissive") okHttpClient: OkHttpClient,
    ) : this(
        okHttpClient = okHttpClient,
        parser = MatroskaProbeParser(),
        muestreador = MuestreadorSubtitulos(),
        timeoutMs = TIMEOUT_MS,
        timeoutProxyMs = TIMEOUT_PROXY_MS,
        maxPeticiones = MAX_PETICIONES,
        maxBytes = MAX_BYTES,
    )

    internal constructor(
        okHttpClient: OkHttpClient,
        timeoutMs: Long,
        maxPeticiones: Int,
        maxBytes: Int,
        timeoutProxyMs: Long = TIMEOUT_PROXY_MS,
    ) : this(
        okHttpClient = okHttpClient,
        parser = MatroskaProbeParser(),
        muestreador = MuestreadorSubtitulos(),
        timeoutMs = timeoutMs,
        timeoutProxyMs = timeoutProxyMs,
        maxPeticiones = maxPeticiones,
        maxBytes = maxBytes,
    )

    // Límites de concurrencia: 2 probes en total y 1 por host, para
    // no disparar ráfagas contra el mismo debrid.
    private val semaforoGlobal = Semaphore(2)
    private val semaforosPorHost = ConcurrentHashMap<String, Semaphore>()

    private fun semaforoDeHost(host: String): Semaphore {
        semaforosPorHost[host]?.let { return it }
        val nuevo = Semaphore(1)
        return semaforosPorHost.putIfAbsent(host, nuevo) ?: nuevo
    }

    /** ¿Merece la pena probar este stream tal como viene? */
    fun esProbable(stream: Stream): Boolean {
        if (stream.isUsenet() || stream.isYouTube() || stream.isExternal()) return false
        val url = stream.getStreamUrl() ?: return false
        val httpUrl = url.toHttpUrlOrNull() ?: return false
        if (httpUrl.scheme != "http" && httpUrl.scheme != "https") return false

        val extension = extensionDe(stream, httpUrl.encodedPath)
        return extension == null || extension == "mkv" || extension == "webm"
    }

    private fun extensionDe(stream: Stream, encodedPath: String): String? {
        val nombre = stream.behaviorHints?.filename
            ?.takeIf { it.isNotBlank() }
            ?: encodedPath.substringAfterLast('/')
        val extension = nombre.substringAfterLast('.', "")
            .lowercase()
            .takeIf { it.isNotEmpty() && it.length <= 5 && it.all { c -> c.isLetterOrDigit() } }
        return extension
    }

    suspend fun probar(stream: Stream): ResultadoProbing {
        if (!esProbable(stream)) return ResultadoProbing.NO_CONCLUYENTE
        val url = stream.getStreamUrl() ?: return ResultadoProbing.NO_CONCLUYENTE
        val host = url.toHttpUrlOrNull()?.host ?: return ResultadoProbing.NO_CONCLUYENTE

        return try {
            withTimeoutOrNull(timeoutMs + timeoutProxyMs) {
                semaforoGlobal.withPermit {
                    semaforoDeHost(host).withPermit {
                        ejecutarProbing(stream, url)
                    }
                }
            } ?: ResultadoProbing.NO_CONCLUYENTE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ResultadoProbing.NO_CONCLUYENTE
        }
    }

    /**
     * Prueba los primeros [maxCandidatos] streams probables en
     * paralelo (con los semáforos de arriba) y cancela el resto en
     * cuanto uno confirma castellano. Clave: `stableKey()` del stream.
     */
    suspend fun probarCandidatos(
        streams: List<Stream>,
        maxCandidatos: Int = MAX_CANDIDATOS,
    ): Map<String, ResultadoProbing> = coroutineScope {
        val candidatos = streams.filter { esProbable(it) }.take(maxCandidatos)
        val trabajos = candidatos.map { stream -> async { probar(stream) } }

        val resultados = mutableMapOf<String, ResultadoProbing>()
        for ((stream, trabajo) in candidatos.zip(trabajos)) {
            val resultado = trabajo.await()
            resultados[stream.stableKey()] = resultado
            if (resultado.veredicto == VeredictoContenedor.CASTELLANO_CONFIRMADO ||
                resultado.veredicto == VeredictoContenedor.DUAL_CON_CASTELLANO
            ) {
                trabajos.forEach { it.cancel() }
                break
            }
        }
        resultados
    }

    private suspend fun ejecutarProbing(stream: Stream, url: String): ResultadoProbing {
        val fuente = FuenteRangosHttp(
            okHttpClient = okHttpClient,
            url = url,
            headers = stream.behaviorHints?.proxyHeaders?.request.orEmpty(),
            tamanoTotalInicial = stream.behaviorHints?.videoSize?.takeIf { it > 0 }
                ?: stream.debridCacheStatus?.cachedSize?.takeIf { it > 0 },
            maxPeticiones = maxPeticiones,
            maxBytes = maxBytes,
        )
        val inspeccion = withTimeoutOrNull(timeoutMs) {
            parser.inspeccionarDetallado(fuente)
        }
        val inventario = inspeccion?.inventario
        var veredicto = inventario?.let { DeduccionVeredicto.deducir(it) }
            ?: VeredictoContenedor.NO_CONCLUYENTE
        var resultadoProxy: ResultadoProxySubtitulos? = null
        var proxyCompletado = true

        // Fase 2: solo un ambiguo con pista de subtítulos de texto
        // merece el muestreo, con su sub-presupuesto y timeout extra.
        if (veredicto == VeredictoContenedor.ESPANOL_AMBIGUO && inspeccion != null &&
            muestreador.tienePistaAprovechable(inspeccion)
        ) {
            fuente.ampliarPresupuesto(
                MuestreadorSubtitulos.MAX_PETICIONES,
                MuestreadorSubtitulos.MAX_BYTES,
            )
            val muestra = withTimeoutOrNull(timeoutProxyMs) {
                muestreador.muestrear(fuente, inspeccion)
            }
            if (muestra != null && muestra.esSuficiente) {
                resultadoProxy = SubtituloForenseAnalyzer.analizar(
                    muestra.lineasDialogo,
                    muestra.lineasCreditos,
                )
                veredicto = veredicto.conProxySubtitulos(resultadoProxy)
            } else {
                proxyCompletado = false
            }
        }

        return ResultadoProbing(
            veredicto = veredicto,
            inventario = inventario,
            peticiones = fuente.peticiones,
            bytesDescargados = fuente.bytesDescargados,
            resultadoProxy = resultadoProxy,
            proxyCompletado = proxyCompletado,
        )
    }

    companion object {
        val NO_CONCLUYENTE = ResultadoProbing(
            veredicto = VeredictoContenedor.NO_CONCLUYENTE,
            inventario = null,
            peticiones = 0,
            bytesDescargados = 0,
        )
    }
}

/**
 * Probing de red de la Fase 1: inspecciona el contenedor de un
 * candidato con peticiones HTTP Range y presupuesto estricto
 * (ver DISENO_FASE1_EBML.md §3).
 *
 * Nunca lanza hacia la UI ni bloquea la reproducción: cualquier
 * problema —sin URL directa, servidor que ignora Range, timeout,
 * presupuesto agotado— produce [VeredictoContenedor.NO_CONCLUYENTE].
 */
@Singleton
class ProbingCastellano private constructor(
    private val okHttpClient: OkHttpClient,
    private val parser: MatroskaProbeParser,
    private val muestreador: MuestreadorSubtitulos,
    private val timeoutMs: Long,
    private val timeoutProxyMs: Long,
    private val maxPeticiones: Int,
    private val maxBytes: Int,
) {

    @Inject
    constructor(
        @Named("addonPermissive") okHttpClient: OkHttpClient,
    ) : this(
        okHttpClient = okHttpClient,
        parser = MatroskaProbeParser(),
        muestreador = MuestreadorSubtitulos(),
        timeoutMs = TIMEOUT_MS,
        timeoutProxyMs = TIMEOUT_PROXY_MS,
        maxPeticiones = MAX_PETICIONES,
        maxBytes = MAX_BYTES,
    )

    internal constructor(
        okHttpClient: OkHttpClient,
        timeoutMs: Long,
        maxPeticiones: Int,
        maxBytes: Int,
        timeoutProxyMs: Long = TIMEOUT_PROXY_MS,
    ) : this(
        okHttpClient = okHttpClient,
        parser = MatroskaProbeParser(),
        muestreador = MuestreadorSubtitulos(),
        timeoutMs = timeoutMs,
        timeoutProxyMs = timeoutProxyMs,
        maxPeticiones = maxPeticiones,
        maxBytes = maxBytes,
    )

    // Límites de concurrencia: 2 probes en total y 1 por host, para
    // no disparar ráfagas contra el mismo debrid.
    private val semaforoGlobal = Semaphore(2)
    private val semaforosPorHost = ConcurrentHashMap<String, Semaphore>()

    private fun semaforoDeHost(host: String): Semaphore {
        semaforosPorHost[host]?.let { return it }
        val nuevo = Semaphore(1)
        return semaforosPorHost.putIfAbsent(host, nuevo) ?: nuevo
    }

    /** ¿Merece la pena probar este stream tal como viene? */
    fun esProbable(stream: Stream): Boolean {
        if (stream.isUsenet() || stream.isYouTube() || stream.isExternal()) return false
        val url = stream.getStreamUrl() ?: return false
        val httpUrl = url.toHttpUrlOrNull() ?: return false
        if (httpUrl.scheme != "http" && httpUrl.scheme != "https") return false

        val extension = extensionDe(stream, httpUrl.encodedPath)
        return extension == null || extension == "mkv" || extension == "webm"
    }

    private fun extensionDe(stream: Stream, encodedPath: String): String? {
        val nombre = stream.behaviorHints?.filename
            ?.takeIf { it.isNotBlank() }
            ?: encodedPath.substringAfterLast('/')
        val extension = nombre.substringAfterLast('.', "")
            .lowercase()
            .takeIf { it.isNotEmpty() && it.length <= 5 && it.all { c -> c.isLetterOrDigit() } }
        return extension
    }

    suspend fun probar(stream: Stream): ResultadoProbing {
        if (!esProbable(stream)) return ResultadoProbing.NO_CONCLUYENTE
        val url = stream.getStreamUrl() ?: return ResultadoProbing.NO_CONCLUYENTE
        val host = url.toHttpUrlOrNull()?.host ?: return ResultadoProbing.NO_CONCLUYENTE

        return try {
            withTimeoutOrNull(timeoutMs + timeoutProxyMs) {
                semaforoGlobal.withPermit {
                    semaforoDeHost(host).withPermit {
                        ejecutarProbing(stream, url)
                    }
                }
            } ?: ResultadoProbing.NO_CONCLUYENTE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ResultadoProbing.NO_CONCLUYENTE
        }
    }

    /**
     * Prueba los primeros [maxCandidatos] streams probables en
     * paralelo (con los semáforos de arriba) y cancela el resto en
     * cuanto uno confirma castellano. Clave: `stableKey()` del stream.
     */
    suspend fun probarCandidatos(
        streams: List<Stream>,
        maxCandidatos: Int = MAX_CANDIDATOS,
    ): Map<String, ResultadoProbing> = coroutineScope {
        val candidatos = streams.filter { esProbable(it) }.take(maxCandidatos)
        val trabajos = candidatos.map { stream -> async { probar(stream) } }

        val resultados = mutableMapOf<String, ResultadoProbing>()
        for ((stream, trabajo) in candidatos.zip(trabajos)) {
            val resultado = trabajo.await()
            resultados[stream.stableKey()] = resultado
            if (resultado.veredicto == VeredictoContenedor.CASTELLANO_CONFIRMADO ||
                resultado.veredicto == VeredictoContenedor.DUAL_CON_CASTELLANO
            ) {
                trabajos.forEach { it.cancel() }
                break
            }
        }
        resultados
    }

    private suspend fun ejecutarProbing(stream: Stream, url: String): ResultadoProbing {
        val fuente = FuenteRangosHttp(
            okHttpClient = okHttpClient,
            url = url,
            headers = stream.behaviorHints?.proxyHeaders?.request.orEmpty(),
            tamanoTotalInicial = stream.behaviorHints?.videoSize?.takeIf { it > 0 }
                ?: stream.debridCacheStatus?.cachedSize?.takeIf { it > 0 },
            maxPeticiones = maxPeticiones,
            maxBytes = maxBytes,
        )
        val inventario = parser.inspeccionar(fuente)
        return ResultadoProbing(
            veredicto = inventario?.let { DeduccionVeredicto.deducir(it) }
                ?: VeredictoContenedor.NO_CONCLUYENTE,
            inventario = inventario,
            peticiones = fuente.peticiones,
            bytesDescargados = fuente.bytesDescargados,
        )
    }

    companion object {
        const val MAX_CANDIDATOS = 3
        private const val TIMEOUT_MS = 4_000L
        private const val TIMEOUT_PROXY_MS = 3_000L
        private const val MAX_PETICIONES = 4
        private const val MAX_BYTES = 512 * 1024
    }
}

/**
 * [FuenteRangos] sobre HTTP Range con presupuesto y caché de
 * ventanas: si el parser pide algo ya descargado, no se repite la
 * petición. Si el servidor ignora Range (200) solo se aprovecha la
 * lectura desde el principio; buscar al final del archivo leyendo y
 * descartando megabytes rompería el presupuesto.
 */
private class FuenteRangosHttp(
    private val okHttpClient: OkHttpClient,
    private val url: String,
    private val headers: Map<String, String>,
    tamanoTotalInicial: Long?,
    maxPeticiones: Int,
    maxBytes: Int,
) : FuenteRangos {

    private var maxPeticiones: Int = maxPeticiones
    private var maxBytes: Int = maxBytes

    /** Sub-presupuesto de la Fase 2, encima del de la Fase 1. */
    fun ampliarPresupuesto(peticionesExtra: Int, bytesExtra: Int) {
        maxPeticiones += peticionesExtra
        maxBytes += bytesExtra
    }

    override var tamanoTotal: Long? = tamanoTotalInicial
        private set

    var peticiones: Int = 0
        private set

    var bytesDescargados: Int = 0
        private set

    private data class Ventana(val inicio: Long, val bytes: ByteArray)

    private val ventanas = mutableListOf<Ventana>()

    override suspend fun leer(inicio: Long, longitud: Int): ByteArray {
        if (inicio < 0 || longitud <= 0) return ByteArray(0)

        ventanas.firstOrNull { ventana ->
            inicio >= ventana.inicio &&
                inicio + longitud <= ventana.inicio + ventana.bytes.size
        }?.let { ventana ->
            val desde = (inicio - ventana.inicio).toInt()
            return ventana.bytes.copyOfRange(desde, desde + longitud)
        }

        if (peticiones >= maxPeticiones) return ByteArray(0)
        val presupuestoRestante = maxBytes - bytesDescargados
        if (presupuestoRestante <= 0) return ByteArray(0)
        val longitudEfectiva = minOf(longitud, presupuestoRestante)

        peticiones++
        val bytes = ejecutarPeticion(inicio, longitudEfectiva)
        bytesDescargados += bytes.size
        if (bytes.isNotEmpty()) {
            ventanas.add(Ventana(inicio, bytes))
        }
        return bytes
    }

    private suspend fun ejecutarPeticion(inicio: Long, longitud: Int): ByteArray {
        val fin = inicio + longitud - 1
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Range", "bytes=$inicio-$fin")
            .header("Accept-Encoding", "identity")
        for ((nombre, valor) in headers) {
            if (nombre.equals("Range", ignoreCase = true) ||
                nombre.equals("Host", ignoreCase = true) ||
                nombre.equals("Content-Length", ignoreCase = true) ||
                nombre.equals("Accept-Encoding", ignoreCase = true)
            ) {
                continue
            }
            requestBuilder.header(nombre, valor)
        }

        val call = okHttpClient.newCall(requestBuilder.build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(ByteArray(0))
                }

                override fun onResponse(call: Call, response: Response) {
                    val bytes = try {
                        procesarRespuesta(response, inicio, longitud)
                    } catch (e: Exception) {
                        ByteArray(0)
                    }
                    if (continuation.isActive) continuation.resume(bytes)
                }
            })
        }
    }

    private fun procesarRespuesta(response: Response, inicio: Long, longitud: Int): ByteArray {
        response.use {
            when (response.code) {
                206 -> {
                    val contentRange = response.header("Content-Range")
                    val rango = parseContentRange(contentRange)
                    if (rango != null) {
                        if (rango.first != inicio) return ByteArray(0)
                        rango.second?.let { total -> tamanoTotal = total }
                    }
                }
                200 -> {
                    // Range ignorado: solo sirve leer desde el principio.
                    if (inicio > 0) return ByteArray(0)
                    response.body?.contentLength()?.takeIf { it > 0 }?.let { total ->
                        tamanoTotal = total
                    }
                }
                416 -> {
                    parseContentRange(response.header("Content-Range"))?.second
                        ?.let { total -> tamanoTotal = total }
                    return ByteArray(0)
                }
                else -> return ByteArray(0)
            }

            val body = response.body ?: return ByteArray(0)
            return leerLimitado(body.byteStream(), longitud)
        }
    }

    /** Lee como máximo [maxBytes] del cuerpo y cierra el stream. */
    private fun leerLimitado(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val salida = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var restantes = maxBytes
        input.use {
            while (restantes > 0) {
                val leidos = it.read(buffer, 0, minOf(buffer.size, restantes))
                if (leidos <= 0) break
                salida.write(buffer, 0, leidos)
                restantes -= leidos
            }
        }
        return salida.toByteArray()
    }

    /**
     * `bytes inicio-fin/total` o `bytes * /total` (sin espacios).
     * Devuelve inicio (o -1) y total si viene.
     */
    private fun parseContentRange(valor: String?): Pair<Long, Long?>? {
        if (valor.isNullOrBlank()) return null
        val limpio = valor.trim().removePrefix("bytes").trim()
        val partes = limpio.split("/")
        if (partes.size != 2) return null
        val inicio = partes[0].substringBefore("-").trim().toLongOrNull() ?: -1L
        val total = partes[1].trim().toLongOrNull()
        return inicio to total
    }
}
