package com.nuvio.tv.castellano

/**
 * Modelos del inventario de pistas leído del contenedor y deducción
 * del veredicto de castellano a partir de él (Fase 1).
 */

enum class TipoPista {
    VIDEO,
    AUDIO,
    SUBTITULOS,
    OTRO,
}

/**
 * Una pista tal como la declara el contenedor Matroska/WebM.
 *
 * [idioma] es el elemento clásico `Language` (ISO 639-2, p. ej. `spa`)
 * e [idiomaBcp47] el elemento `LanguageBCP47` (p. ej. `es-ES`). Según
 * RFC 9559, si BCP47 está presente manda sobre el clásico:
 * [idiomaEfectivo] aplica esa precedencia.
 */
data class PistaContenedor(
    val numero: Int,
    val uid: Long?,
    val tipo: TipoPista,
    val codecId: String?,
    val nombre: String?,
    val idioma: String?,
    val idiomaBcp47: String?,
    val esDefault: Boolean,
    val esForzada: Boolean,
    val esOriginal: Boolean,
    /** FlagCommentary: pista de comentarios, no audio principal. */
    val esComentario: Boolean,
    val canales: Int?,
    /** Frames comprimidos con zlib (ContentEncodings); hay que inflarlos. */
    val compresionZlib: Boolean = false,
) {
    val idiomaEfectivo: String?
        get() = idiomaBcp47?.takeIf { it.isNotBlank() } ?: idioma
}

/**
 * Resultado de inspeccionar un contenedor: sus pistas y, si el
 * elemento Tags estaba accesible, las etiquetas por UID de pista.
 */
data class InventarioContenedor(
    val pistas: List<PistaContenedor>,
    val etiquetasPorPistaUid: Map<Long, Map<String, String>> = emptyMap(),
) {
    val pistasAudio: List<PistaContenedor>
        get() = pistas.filter { it.tipo == TipoPista.AUDIO }

    /** Audio principal: excluye comentarios, que no cuentan como evidencia. */
    val pistasAudioPrincipal: List<PistaContenedor>
        get() = pistasAudio.filter { !it.esComentario }
}

/**
 * Veredicto sobre el audio en español de un archivo, deducido de su
 * contenedor. Manda sobre la clasificación por nombre de archivo:
 * un `SOLO_LATINO` se descarta en modo Solo Castellano aunque el
 * nombre diga "Castellano".
 *
 * [NO_CONCLUYENTE] no lo produce la deducción: es el valor para
 * cuando el probing no pudo inspeccionar el archivo.
 */
enum class VeredictoContenedor {
    /** Hay pista de castellano confirmada y ninguna latina. */
    CASTELLANO_CONFIRMADO,

    /** Castellano y latino conviven en el mismo archivo. */
    DUAL_CON_CASTELLANO,

    /**
     * Hay una pista latina explícita y otra española sin marcar:
     * la no marcada se deduce castellano.
     */
    ESPANOL_DEDUCIDO,

    /** Hay español seguro, pero el dialecto no se puede saber. */
    ESPANOL_AMBIGUO,

    /**
     * Ambiguo por contenedor, pero el diálogo de los subtítulos
     * incrustados parece peninsular (proxy de la Fase 2). Probable,
     * no confirmado: la correlación subtítulos-audio no está validada.
     */
    CASTELLANO_PROBABLE_SUBTITULOS,

    /**
     * Ambiguo por contenedor, pero el diálogo de los subtítulos
     * incrustados parece latinoamericano. Se hunde en la lista, pero
     * nunca desaparece solo por el proxy.
     */
    LATINO_PROBABLE_SUBTITULOS,

    /** El único español del archivo es latinoamericano. */
    SOLO_LATINO,

    /** Ninguna pista de audio principal en español. */
    SIN_ESPANOL,

    /** No se pudo inspeccionar el contenedor. */
    NO_CONCLUYENTE,
}

/** Clasificación de una pista suelta según su idioma y su nombre. */
/**
 * Aplica el proxy de subtítulos (Fase 2) a un veredicto: solo un
 * [VeredictoContenedor.ESPANOL_AMBIGUO] puede pasar a probable. Un
 * veredicto fuerte del contenedor nunca lo rebaja el proxy.
 */
fun VeredictoContenedor.conProxySubtitulos(
    resultado: ResultadoProxySubtitulos?,
): VeredictoContenedor {
    if (this != VeredictoContenedor.ESPANOL_AMBIGUO || resultado == null) return this
    return when (resultado.tendencia) {
        ResultadoProxySubtitulos.Tendencia.PENINSULAR ->
            VeredictoContenedor.CASTELLANO_PROBABLE_SUBTITULOS
        ResultadoProxySubtitulos.Tendencia.LATINO ->
            VeredictoContenedor.LATINO_PROBABLE_SUBTITULOS
        ResultadoProxySubtitulos.Tendencia.INDETERMINADO -> this
    }
}

enum class ClasePistaEspanol {
    CASTELLANO,
    LATINO,
    ESPANOL_AMBIGUO,
    NO_ESPANOL,
}

object DeduccionVeredicto {

    /**
     * Clasifica una pista. El código BCP47 explícito manda sobre el
     * nombre: `es-419` con nombre "Castellano" es latino, y `es-ES`
     * con nombre "Latino" es castellano. Sin código útil, decide el
     * nombre; un idioma no español declarado no se rescata por el
     * nombre, salvo que sea indeterminado (`und` o ausente).
     */
    fun clasificarPista(pista: PistaContenedor): ClasePistaEspanol {
        val codigo = pista.idiomaEfectivo
        if (MarcadoresIdioma.esCodigoCastellano(codigo)) return ClasePistaEspanol.CASTELLANO
        if (MarcadoresIdioma.esCodigoLatino(codigo)) return ClasePistaEspanol.LATINO

        if (MarcadoresIdioma.esCodigoEspanol(codigo)) {
            return when {
                MarcadoresIdioma.esNombreCastellano(pista.nombre) -> ClasePistaEspanol.CASTELLANO
                MarcadoresIdioma.esNombreLatino(pista.nombre) -> ClasePistaEspanol.LATINO
                else -> ClasePistaEspanol.ESPANOL_AMBIGUO
            }
        }

        if (MarcadoresIdioma.esCodigoIndeterminado(codigo)) {
            return when {
                MarcadoresIdioma.esNombreCastellano(pista.nombre) -> ClasePistaEspanol.CASTELLANO
                MarcadoresIdioma.esNombreLatino(pista.nombre) -> ClasePistaEspanol.LATINO
                else -> ClasePistaEspanol.NO_ESPANOL
            }
        }

        return ClasePistaEspanol.NO_ESPANOL
    }

    /** Deduce el veredicto del archivo desde su audio principal. */
    fun deducir(inventario: InventarioContenedor): VeredictoContenedor {
        val clases = inventario.pistasAudioPrincipal.map { clasificarPista(it) }
        val hayCastellano = ClasePistaEspanol.CASTELLANO in clases
        val hayLatino = ClasePistaEspanol.LATINO in clases
        val hayAmbiguo = ClasePistaEspanol.ESPANOL_AMBIGUO in clases

        return when {
            hayCastellano && hayLatino -> VeredictoContenedor.DUAL_CON_CASTELLANO
            hayCastellano -> VeredictoContenedor.CASTELLANO_CONFIRMADO
            hayAmbiguo && hayLatino -> VeredictoContenedor.ESPANOL_DEDUCIDO
            hayAmbiguo -> VeredictoContenedor.ESPANOL_AMBIGUO
            hayLatino -> VeredictoContenedor.SOLO_LATINO
            else -> VeredictoContenedor.SIN_ESPANOL
        }
    }

    /**
     * Pista de audio principal que conviene reproducir: la de
     * castellano con más canales, la deducida si no hay confirmada,
     * o la ambigua. `null` si no hay español aprovechable.
     */
    fun pistaRecomendada(inventario: InventarioContenedor): PistaContenedor? {
        val principal = inventario.pistasAudioPrincipal
        val porClase = principal.groupBy { clasificarPista(it) }

        val candidatas = porClase[ClasePistaEspanol.CASTELLANO]
            ?: porClase[ClasePistaEspanol.ESPANOL_AMBIGUO]
            ?: return null

        return candidatas.maxWithOrNull(
            compareBy<PistaContenedor> { it.canales ?: 0 }
                .thenBy { if (it.esDefault) 1 else 0 },
        )
    }
}
