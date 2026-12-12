package com.nuvio.tv.castellano

import android.content.Context
import com.google.gson.Gson
import com.nuvio.tv.domain.model.Stream
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Identidad estable de un archivo para cachear su veredicto.
 *
 * La URL nunca es identidad: los enlaces de debrid caducan y llevan
 * firma. En orden de preferencia: infoHash + índice de archivo,
 * infoHash + nombre de archivo, o moviehash + tamaño.
 */
object IdentidadArchivo {

    fun clavePara(stream: Stream): String? {
        val infoHash = stream.getEffectiveInfoHash()
            ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (infoHash != null) {
            val fileIdx = stream.getEffectiveFileIdx()
            if (fileIdx != null) return "ih:$infoHash:$fileIdx"
            val filename = stream.behaviorHints?.filename
                ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (filename != null) return "ih:$infoHash:fn:$filename"
            return null
        }

        val videoHash = stream.behaviorHints?.videoHash
            ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val tamano = tamanoConocido(stream)
        if (videoHash != null && tamano != null) return "mh:$videoHash:$tamano"

        return null
    }

    /** Tamaño del archivo según las fuentes que ya trae el stream. */
    fun tamanoConocido(stream: Stream): Long? =
        stream.behaviorHints?.videoSize?.takeIf { it > 0 }
            ?: stream.debridCacheStatus?.cachedSize?.takeIf { it > 0 }
            ?: stream.clientResolve?.stream?.raw?.size?.takeIf { it > 0 }
}

/** Veredicto recuperado de la caché local. */
data class VeredictoCacheado(
    val veredicto: VeredictoContenedor,
    val inventario: InventarioContenedor,
    val guardadoEnMs: Long,
    val resultadoProxy: ResultadoProxySubtitulos? = null,
)

/**
 * Caché local persistente de veredictos por identidad de archivo.
 *
 * Un archivo no cambia de pistas, así que no hay caducidad por
 * tiempo: hay versión de formato (si el parser o la deducción
 * cambian de forma incompatible, se descarta todo) y tope de
 * entradas con expulsión LRU. Sin dependencias nuevas: JSON con
 * Gson, como ya hace el resto del proyecto, en `filesDir`.
 */
@Singleton
class CacheVeredictos private constructor(
    private val archivo: File,
    private val maxEntradas: Int,
    private val reloj: () -> Long,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        archivo = File(context.filesDir, NOMBRE_ARCHIVO),
        maxEntradas = MAX_ENTRADAS,
        reloj = System::currentTimeMillis,
    )

    internal constructor(
        archivo: File,
        maxEntradas: Int,
    ) : this(
        archivo = archivo,
        maxEntradas = maxEntradas,
        reloj = System::currentTimeMillis,
    )

    private data class Entrada(
        val veredicto: VeredictoContenedor,
        val inventario: InventarioContenedor,
        val tamanoArchivo: Long?,
        val guardadoEnMs: Long,
        var ultimoAccesoMs: Long,
        val resultadoProxy: ResultadoProxySubtitulos? = null,
    )

    private data class ArchivoCache(
        val version: Int,
        val entradas: Map<String, Entrada>,
    )

    private val gson = Gson()
    private val mutex = Mutex()
    private var entradas: MutableMap<String, Entrada>? = null

    suspend fun obtener(stream: Stream): VeredictoCacheado? {
        val clave = IdentidadArchivo.clavePara(stream) ?: return null
        val tamanoEsperado = IdentidadArchivo.tamanoConocido(stream)
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                val mapa = cargar()
                val entrada = mapa[clave] ?: return@withLock null
                // Misma identidad pero otro tamaño: no es el mismo
                // archivo (p. ej. un pack reempaquetado). Fuera.
                if (tamanoEsperado != null && entrada.tamanoArchivo != null &&
                    tamanoEsperado != entrada.tamanoArchivo
                ) {
                    mapa.remove(clave)
                    persistir(mapa)
                    return@withLock null
                }
                entrada.ultimoAccesoMs = reloj()
                VeredictoCacheado(
                    veredicto = entrada.veredicto,
                    inventario = entrada.inventario,
                    guardadoEnMs = entrada.guardadoEnMs,
                    resultadoProxy = entrada.resultadoProxy,
                )
            }
        }
    }

    /**
     * Veredictos en caché para una lista de streams, por `stableKey()`.
     * Una sola pasada con el mutex tomado, para la primera emisión
     * del decorador sin esperar a la red.
     */
    suspend fun obtenerTodos(streams: List<Stream>): Map<String, VeredictoContenedor> {
        if (streams.isEmpty()) return emptyMap()
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                val mapa = cargar()
                val resultado = mutableMapOf<String, VeredictoContenedor>()
                for (stream in streams) {
                    val clave = IdentidadArchivo.clavePara(stream) ?: continue
                    val entrada = mapa[clave] ?: continue
                    val tamanoEsperado = IdentidadArchivo.tamanoConocido(stream)
                    if (tamanoEsperado != null && entrada.tamanoArchivo != null &&
                        tamanoEsperado != entrada.tamanoArchivo
                    ) {
                        continue
                    }
                    entrada.ultimoAccesoMs = reloj()
                    resultado[stream.stableKey()] = entrada.veredicto
                }
                resultado
            }
        }
    }

    /**
     * Guarda el resultado de un probing. Los no concluyentes no se
     * cachean: un fallo de red de hoy no debe tapar el archivo para
     * siempre.
     */
    suspend fun guardar(stream: Stream, resultado: ResultadoProbing) {
        val inventario = resultado.inventario ?: return
        if (resultado.veredicto == VeredictoContenedor.NO_CONCLUYENTE) return
        // Ambiguo sin proxy completado: no cachear, para que la
        // próxima visita reintente el muestreo de subtítulos.
        if (resultado.veredicto == VeredictoContenedor.ESPANOL_AMBIGUO &&
            !resultado.proxyCompletado
        ) {
            return
        }
        val clave = IdentidadArchivo.clavePara(stream) ?: return

        withContext(Dispatchers.IO) {
            mutex.withLock {
                val mapa = cargar()
                val ahora = reloj()
                mapa[clave] = Entrada(
                    veredicto = resultado.veredicto,
                    inventario = inventario,
                    tamanoArchivo = IdentidadArchivo.tamanoConocido(stream),
                    guardadoEnMs = ahora,
                    ultimoAccesoMs = ahora,
                    resultadoProxy = resultado.resultadoProxy,
                )
                expulsarSiSobra(mapa)
                persistir(mapa)
            }
        }
    }

    suspend fun limpiar() {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                entradas = mutableMapOf()
                runCatching { archivo.delete() }
            }
        }
    }

    private fun expulsarSiSobra(mapa: MutableMap<String, Entrada>) {
        while (mapa.size > maxEntradas) {
            val masAntigua = mapa.entries.minByOrNull { it.value.ultimoAccesoMs } ?: break
            mapa.remove(masAntigua.key)
        }
    }

    private fun cargar(): MutableMap<String, Entrada> {
        entradas?.let { return it }
        val cargadas = runCatching {
            if (!archivo.exists()) return@runCatching null
            val contenido = archivo.readText()
            if (contenido.isBlank()) return@runCatching null
            val datos = gson.fromJson(contenido, ArchivoCache::class.java)
            if (datos == null || datos.version != VERSION_CACHE) {
                null
            } else {
                datos.entradas.toMutableMap()
            }
        }.getOrNull() ?: mutableMapOf()
        entradas = cargadas
        return cargadas
    }

    private fun persistir(mapa: Map<String, Entrada>) {
        runCatching {
            archivo.parentFile?.mkdirs()
            val temporal = File(archivo.parentFile, archivo.name + ".tmp")
            temporal.writeText(gson.toJson(ArchivoCache(VERSION_CACHE, mapa)))
            if (!temporal.renameTo(archivo)) {
                temporal.copyTo(archivo, overwrite = true)
                temporal.delete()
            }
        }
    }

    companion object {
        private const val NOMBRE_ARCHIVO = "castellano_veredictos.json"
        // v2: entradas con resultado del proxy de subtítulos. Las
        // entradas v1 se descartan para que los ambiguos cacheados
        // sin proxy vuelvan a probarse con la Fase 2.
        private const val VERSION_CACHE = 2
        private const val MAX_ENTRADAS = 2_000
    }
}
