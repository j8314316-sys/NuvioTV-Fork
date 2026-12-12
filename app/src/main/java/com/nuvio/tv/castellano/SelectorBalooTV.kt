package com.nuvio.tv.castellano

import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState

/**
 * Capa 2: Filtrado estricto y puntuación determinista (Scoring Engine).
 *
 * Si un stream trae veredicto de contenedor (Fase 1, por `stableKey()`),
 * el veredicto manda sobre la clasificación por nombre: un confirmado
 * por contenedor queda por encima de un confirmado solo por metadatos,
 * y un solo-latino por contenedor se descarta en modo Solo Castellano
 * aunque el nombre diga "Castellano". En modo VOSE el veredicto solo
 * descarta el latino explícito, porque un archivo sin español es
 * precisamente lo que ese modo busca.
 */
object SelectorBalooTV {

    private const val PUNTOS_CONFIRMADO = 100_000
    private const val PUNTOS_DUAL_MULTI_CONFIRMADO = 80_000
    private const val PUNTOS_AMBIGUO = 50_000
    private const val PUNTOS_VOSE = 40_000

    // Bandas de veredicto de contenedor, por encima de las de metadatos.
    private const val PUNTOS_VEREDICTO_CONFIRMADO = 130_000
    private const val PUNTOS_VEREDICTO_DUAL = 120_000
    private const val PUNTOS_VEREDICTO_DEDUCIDO = 110_000
    private const val PUNTOS_VEREDICTO_AMBIGUO = 60_000

    // Bandas del proxy de subtítulos (Fase 2): probable, no confirmado.
    // El probable castellano queda bajo el confirmado por nombre y el
    // probable latino se hunde bajo cualquier ambiguo, sin desaparecer.
    private const val PUNTOS_PROBABLE_CASTELLANO = 90_000
    private const val PUNTOS_PROBABLE_LATINO = 10_000

    private const val PUNTOS_CACHED_DEBRID = 10_000
    private const val PUNTOS_4K = 4_000
    private const val PUNTOS_1080P = 2_000
    private const val PUNTOS_720P = 500
    private const val PUNTOS_DV = 1_000
    private const val PUNTOS_HDR = 800

    private val REGEX_4K = Regex("""\b(4K|2160P|UHD)\b""")
    private val REGEX_1080P = Regex("""\b1080P\b""")
    private val REGEX_720P = Regex("""\b720P\b""")
    private val REGEX_DV = Regex("""\b(DV|DOLBY\s*VISION)\b""")
    private val REGEX_HDR = Regex("""\b(HDR10\+|HDR10|HDR)\b""")

    fun calcularPuntaje(
        stream: Stream,
        clasificacion: ClasificacionCastellano,
        mode: CastellanoMode,
        veredicto: VeredictoContenedor? = null
    ): Int {
        val vector = ClasificadorIdioma.construirVector(stream)

        val pIdioma = puntosIdioma(clasificacion, mode, veredicto)

        val pCache = if (
            stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED ||
            stream.isDirectDebrid()
        ) {
            PUNTOS_CACHED_DEBRID
        } else {
            0
        }

        val pResolucion = when {
            REGEX_4K.containsMatchIn(vector) -> PUNTOS_4K
            REGEX_1080P.containsMatchIn(vector) -> PUNTOS_1080P
            REGEX_720P.containsMatchIn(vector) -> PUNTOS_720P
            else -> 0
        }

        val pColor = when {
            REGEX_DV.containsMatchIn(vector) -> PUNTOS_DV
            REGEX_HDR.containsMatchIn(vector) -> PUNTOS_HDR
            else -> 0
        }

        return pIdioma + pCache + pResolucion + pColor
    }

    private fun puntosIdioma(
        clasificacion: ClasificacionCastellano,
        mode: CastellanoMode,
        veredicto: VeredictoContenedor?
    ): Int {
        if (mode != CastellanoMode.VOSE) {
            when (veredicto) {
                VeredictoContenedor.CASTELLANO_CONFIRMADO -> return PUNTOS_VEREDICTO_CONFIRMADO
                VeredictoContenedor.DUAL_CON_CASTELLANO -> return PUNTOS_VEREDICTO_DUAL
                VeredictoContenedor.ESPANOL_DEDUCIDO -> return PUNTOS_VEREDICTO_DEDUCIDO
                VeredictoContenedor.ESPANOL_AMBIGUO -> return PUNTOS_VEREDICTO_AMBIGUO
                VeredictoContenedor.CASTELLANO_PROBABLE_SUBTITULOS ->
                    return PUNTOS_PROBABLE_CASTELLANO
                VeredictoContenedor.LATINO_PROBABLE_SUBTITULOS ->
                    return PUNTOS_PROBABLE_LATINO
                VeredictoContenedor.SOLO_LATINO,
                VeredictoContenedor.SIN_ESPANOL -> return 0
                VeredictoContenedor.NO_CONCLUYENTE, null -> Unit
            }
        }

        return when (clasificacion.nivel) {
            NivelConfianzaCastellano.CONFIRMADO,
            NivelConfianzaCastellano.DEDUCIDO -> {
                if (clasificacion.esDualOMulti) PUNTOS_DUAL_MULTI_CONFIRMADO else PUNTOS_CONFIRMADO
            }
            NivelConfianzaCastellano.AMBIGUO -> PUNTOS_AMBIGUO
            NivelConfianzaCastellano.NO_CASTELLANO -> {
                if (mode == CastellanoMode.VOSE && clasificacion.esVose && !clasificacion.descartadoPorLatino) {
                    PUNTOS_VOSE
                } else {
                    0
                }
            }
        }
    }

    /** ¿Este stream es candidato a probing? Ambiguo por metadatos. */
    fun esAmbiguoParaProbing(stream: Stream, contentType: String? = null): Boolean {
        val clasificacion = ClasificadorIdioma.clasificar(stream, contentType)
        return clasificacion.nivel == NivelConfianzaCastellano.AMBIGUO &&
            !clasificacion.descartadoPorLatino
    }

    private data class Evaluado(
        val stream: Stream,
        val clasificacion: ClasificacionCastellano,
        val veredicto: VeredictoContenedor?,
        val puntaje: Int,
    )

    fun filtrarYOrdenarStreams(
        streams: List<Stream>,
        mode: CastellanoMode,
        contentType: String? = null,
        veredictos: Map<String, VeredictoContenedor> = emptyMap()
    ): List<Stream> {
        if (streams.isEmpty() || mode == CastellanoMode.DESACTIVADO) return streams

        val evaluados = streams.map { stream ->
            val clasificacion = ClasificadorIdioma.clasificar(stream, contentType)
            val veredicto = veredictos[stream.stableKey()]
            Evaluado(
                stream = stream,
                clasificacion = clasificacion,
                veredicto = veredicto,
                puntaje = calcularPuntaje(stream, clasificacion, mode, veredicto),
            )
        }

        val filtrados = evaluados.filter { evaluado ->
            seQueda(evaluado, mode)
        }

        return filtrados
            .sortedByDescending { it.puntaje }
            .map { it.stream }
    }

    private fun seQueda(evaluado: Evaluado, mode: CastellanoMode): Boolean {
        val clasificacion = evaluado.clasificacion
        val veredicto = evaluado.veredicto

        // El contenedor manda: latino o sin español confirmado fuera
        // en Solo Castellano, aunque el nombre diga otra cosa. En
        // Preferir se quedan al fondo; en VOSE solo sale el latino.
        if (veredicto == VeredictoContenedor.SOLO_LATINO) {
            return mode == CastellanoMode.PREFERIR_CASTELLANO
        }
        if (veredicto == VeredictoContenedor.SIN_ESPANOL) {
            return mode != CastellanoMode.SOLO_CASTELLANO
        }
        // Y al revés: castellano confirmado por contenedor se queda
        // aunque los metadatos lo marcaran como latino.
        if (veredicto == VeredictoContenedor.CASTELLANO_CONFIRMADO ||
            veredicto == VeredictoContenedor.DUAL_CON_CASTELLANO ||
            veredicto == VeredictoContenedor.ESPANOL_DEDUCIDO ||
            veredicto == VeredictoContenedor.ESPANOL_AMBIGUO ||
            veredicto == VeredictoContenedor.CASTELLANO_PROBABLE_SUBTITULOS ||
            // El proxy nunca descarta por sí solo: probable latino se
            // hunde por puntuación, pero se queda en todos los modos.
            veredicto == VeredictoContenedor.LATINO_PROBABLE_SUBTITULOS
        ) {
            return true
        }

        return when (mode) {
            CastellanoMode.SOLO_CASTELLANO ->
                !clasificacion.descartadoPorLatino &&
                    (clasificacion.nivel == NivelConfianzaCastellano.CONFIRMADO ||
                        clasificacion.nivel == NivelConfianzaCastellano.DEDUCIDO ||
                        clasificacion.nivel == NivelConfianzaCastellano.AMBIGUO) &&
                    evaluado.puntaje >= PUNTOS_AMBIGUO
            CastellanoMode.PREFERIR_CASTELLANO,
            CastellanoMode.VOSE ->
                !clasificacion.descartadoPorLatino
            CastellanoMode.DESACTIVADO -> true
        }
    }

    fun filtrarYOrdenarAddonStreams(
        addonStreamsList: List<AddonStreams>,
        mode: CastellanoMode,
        contentType: String? = null,
        veredictos: Map<String, VeredictoContenedor> = emptyMap()
    ): List<AddonStreams> {
        if (addonStreamsList.isEmpty()) return addonStreamsList
        return addonStreamsList.mapNotNull { addonStreams ->
            val ordenados = filtrarYOrdenarStreams(
                addonStreams.streams, mode, contentType, veredictos,
            )
            if (ordenados.isEmpty() && mode == CastellanoMode.SOLO_CASTELLANO) {
                null
            } else {
                addonStreams.copy(streams = ordenados)
            }
        }
    }
}
