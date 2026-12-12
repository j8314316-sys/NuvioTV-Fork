package com.nuvio.tv.castellano

import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.repository.StreamRepositoryImpl
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.repository.StreamRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

/**
 * Decorator de [StreamRepository] que aplica el filtrado y scoring de Castellano
 * sin modificar la lógica interna de [StreamRepositoryImpl].
 *
 * Fase 1: la primera emisión ya lleva los veredictos de contenedor que
 * haya en caché local. Después, en segundo plano, se prueban los
 * Top-3 candidatos ambiguos probables y se cachean sus veredictos.
 * La lista solo se re-emite si un veredicto fuerte cambia la primera
 * fuente y dentro de una ventana corta tras la emisión inicial;
 * el resto de resultados se aplica en la siguiente visita vía caché.
 */
@Singleton
class CastellanoStreamRepositoryDecorator @Inject constructor(
    private val delegate: StreamRepositoryImpl,
    private val playerSettingsDataStore: PlayerSettingsDataStore,
    private val probing: ProbingCastellano,
    private val cacheVeredictos: CacheVeredictos
) : StreamRepository {

    /** Identidades con probing en curso, para no duplicar entre flujos. */
    private val clavesEnCurso = mutableSetOf<String>()

    override fun getStreamsForPrefetch(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?
    ): Flow<NetworkResult<List<AddonStreams>>> {
        return enriquecer(
            delegate.getStreamsForPrefetch(type, videoId, season, episode),
            type,
        )
    }

    override fun setLocalPluginSearchPaused(paused: Boolean) {
        delegate.setLocalPluginSearchPaused(paused)
    }

    override fun dropStaleSearches(): Int {
        return delegate.dropStaleSearches()
    }

    override fun stopNextEpisodePluginSearches() {
        delegate.stopNextEpisodePluginSearches()
    }

    override fun sourcesAnsweredExceptPlugins(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?
    ): Boolean {
        return delegate.sourcesAnsweredExceptPlugins(type, videoId, season, episode)
    }

    override fun builtInUsenetAnswered(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        sinceElapsedMs: Long
    ): Boolean {
        return delegate.builtInUsenetAnswered(type, videoId, season, episode, sinceElapsedMs)
    }

    override fun getStreamsFromAllAddons(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        forceRefresh: Boolean,
        priorityBingeGroup: String?,
        preferredPluginOnly: Boolean,
        continuePluginOnly: Boolean,
        contentId: String?
    ): Flow<NetworkResult<List<AddonStreams>>> {
        return enriquecer(
            delegate.getStreamsFromAllAddons(
                type = type,
                videoId = videoId,
                season = season,
                episode = episode,
                forceRefresh = forceRefresh,
                priorityBingeGroup = priorityBingeGroup,
                preferredPluginOnly = preferredPluginOnly,
                continuePluginOnly = continuePluginOnly,
                contentId = contentId
            ),
            type,
        )
    }

    override suspend fun getCachedStreamsFromAllAddons(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?
    ): List<AddonStreams>? {
        val cached = delegate.getCachedStreamsFromAllAddons(type, videoId, season, episode) ?: return null
        val mode = playerSettingsDataStore.playerSettings.first().castellanoMode
        CastellanoModeActual.modo = mode
        val veredictos = cacheVeredictos.obtenerTodos(cached.flatMap { it.streams })
        return SelectorBalooTV.filtrarYOrdenarAddonStreams(cached, mode, type, veredictos)
    }

    override suspend fun getStreamsFromAddon(
        addon: Addon,
        type: String,
        videoId: String
    ): NetworkResult<List<Stream>> {
        val result = delegate.getStreamsFromAddon(addon, type, videoId)
        val mode = playerSettingsDataStore.playerSettings.first().castellanoMode
        CastellanoModeActual.modo = mode
        return when (result) {
            is NetworkResult.Success -> NetworkResult.Success(
                SelectorBalooTV.filtrarYOrdenarStreams(
                    result.data,
                    mode,
                    type,
                    cacheVeredictos.obtenerTodos(result.data),
                )
            )
            else -> result
        }
    }

    private fun enriquecer(
        fuente: Flow<NetworkResult<List<AddonStreams>>>,
        contentType: String,
    ): Flow<NetworkResult<List<AddonStreams>>> = flow {
        val downstream = this
        combine(fuente, playerSettingsDataStore.playerSettings) { result, settings ->
            result to settings.castellanoMode
        }.collectLatest { (result, mode) ->
            CastellanoModeActual.modo = mode
            if (result !is NetworkResult.Success || mode == CastellanoMode.VOSE ||
                mode == CastellanoMode.DESACTIVADO
            ) {
                downstream.emit(transformResult(result, mode, contentType, emptyMap()))
                return@collectLatest
            }

            val todos = result.data.flatMap { it.streams }
            val veredictosCache = cacheVeredictos.obtenerTodos(todos)
            val inicial = transformResult(result, mode, contentType, veredictosCache)
            val emitidaEnMs = System.currentTimeMillis()
            downstream.emit(inicial)

            val candidatos = seleccionarCandidatos(inicial, contentType, veredictosCache)
            // Solo conteos, sin títulos ni URLs (adb logcat -s CastellanoProbing).
            Log.d(
                TAG,
                "modo=$mode streams=${todos.size} veredictosCache=${veredictosCache.size} " +
                    "candidatosProbing=${candidatos.size}",
            )
            if (candidatos.isEmpty()) return@collectLatest

            val claves = candidatos.mapNotNull { IdentidadArchivo.clavePara(it) }
            try {
                val resultados = probing.probarCandidatos(candidatos)
                val nuevosVeredictos = veredictosCache.toMutableMap()
                for (candidato in candidatos) {
                    val resultado = resultados[candidato.stableKey()] ?: continue
                    cacheVeredictos.guardar(candidato, resultado)
                    if (resultado.veredicto != VeredictoContenedor.NO_CONCLUYENTE) {
                        nuevosVeredictos[candidato.stableKey()] = resultado.veredicto
                    }
                }
                if (nuevosVeredictos.size == veredictosCache.size) return@collectLatest

                val reordenado = transformResult(result, mode, contentType, nuevosVeredictos)
                val dentroDeVentana =
                    System.currentTimeMillis() - emitidaEnMs <= VENTANA_REEMISION_MS
                val cambiaTop1 = primeraClave(inicial) != primeraClave(reordenado)
                Log.d(
                    TAG,
                    "veredictosNuevos=${nuevosVeredictos.size - veredictosCache.size} " +
                        "dentroDeVentana=$dentroDeVentana cambiaTop1=$cambiaTop1 " +
                        "reemite=${dentroDeVentana && cambiaTop1}",
                )
                if (dentroDeVentana && cambiaTop1) {
                    downstream.emit(reordenado)
                }
            } finally {
                synchronized(clavesEnCurso) { clavesEnCurso.removeAll(claves.toSet()) }
            }
        }
    }

    /**
     * Top-3 ambiguos probables y cacheados en debrid, sin veredicto
     * conocido ni probing ya en curso para la misma identidad.
     */
    private fun seleccionarCandidatos(
        inicial: NetworkResult<List<AddonStreams>>,
        contentType: String,
        veredictosConocidos: Map<String, VeredictoContenedor>,
    ): List<Stream> {
        if (inicial !is NetworkResult.Success) return emptyList()
        val candidatos = inicial.data
            .flatMap { it.streams }
            .filter { stream ->
                stream.stableKey() !in veredictosConocidos &&
                    SelectorBalooTV.esAmbiguoParaProbing(stream, contentType) &&
                    probing.esProbable(stream) &&
                    (stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED ||
                        stream.isDirectDebrid())
            }
            .take(ProbingCastellano.MAX_CANDIDATOS)

        // Reservar identidades para que otro flujo no reprobe lo mismo.
        return synchronized(clavesEnCurso) {
            candidatos.filter { stream ->
                val clave = IdentidadArchivo.clavePara(stream) ?: return@filter false
                clavesEnCurso.add(clave)
            }
        }
    }

    private fun primeraClave(
        result: NetworkResult<List<AddonStreams>>,
    ): String? {
        if (result !is NetworkResult.Success) return null
        return result.data.firstNotNullOfOrNull { addonStreams ->
            addonStreams.streams.firstOrNull()?.stableKey()
        }
    }

    private fun transformResult(
        result: NetworkResult<List<AddonStreams>>,
        mode: CastellanoMode,
        contentType: String,
        veredictos: Map<String, VeredictoContenedor>
    ): NetworkResult<List<AddonStreams>> {
        return when (result) {
            is NetworkResult.Success -> NetworkResult.Success(
                SelectorBalooTV.filtrarYOrdenarAddonStreams(
                    result.data, mode, contentType, veredictos,
                )
            )
            else -> result
        }
    }

    companion object {
        private const val TAG = "CastellanoProbing"
        // Fase 1 (4 s) + proxy de subtítulos (3 s) + margen: si el
        // Top-1 cambia dentro de esta ventana, se re-emite la lista.
        private const val VENTANA_REEMISION_MS = 10_000L
    }
}
