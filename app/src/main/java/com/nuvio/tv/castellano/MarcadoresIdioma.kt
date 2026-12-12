package com.nuvio.tv.castellano

import java.text.Normalizer

/**
 * Marcadores de dialecto español como funciones puras sobre texto.
 *
 * Los comparten la Capa 4 (pistas de Media3, vía [AudioCastellano]) y
 * la Fase 1 (pistas del contenedor, vía [DeduccionVeredicto]), para
 * que un mismo nombre se interprete igual en los dos sitios.
 *
 * Los nombres se comparan por tokens, no por subcadenas: "Relato"
 * contiene "lat" pero no es una pista latina, y "Cast" como token sí
 * es el marcador habitual de la escena española.
 */
object MarcadoresIdioma {

    private val CODIGOS_ESPANOL = setOf("spa", "es", "es-es")
    private val CODIGOS_BCP47_LATINOS = setOf(
        "es-419", "es-mx", "es-la", "es-ar", "es-cl", "es-co", "es-pe",
        "es-ve", "es-ec", "es-uy", "es-py", "es-bo", "es-cr", "es-gt",
        "es-hn", "es-ni", "es-pa", "es-sv", "es-do", "es-pr", "es-cu",
        "es-us",
    )

    private val TOKENS_LATINOS = setOf(
        "latino", "latina", "lat", "latam", "latin", "neutral", "es-419",
        "mexico", "mexicano", "mexicana", "mx",
        "argentina", "argentino", "arg",
        "colombia", "colombiano", "chile", "chileno",
        "peru", "peruano", "venezuela", "venezolano",
    )
    private val TOKENS_CASTELLANO = setOf(
        "castellano", "castilian", "cast", "spain", "espana",
        "iberico", "european", "europeo", "es-es",
    )

    private const val BANDERA_MEXICO = "🇲🇽"
    private const val BANDERA_ESPANA = "🇪🇸"

    /** Normaliza un código de idioma: minúsculas y guiones. */
    fun normalizarCodigo(codigo: String?): String =
        codigo?.trim()?.lowercase()?.replace('_', '-')?.trimEnd('\u0000').orEmpty()

    fun esCodigoEspanol(codigo: String?): Boolean {
        val norm = normalizarCodigo(codigo)
        return norm in CODIGOS_ESPANOL ||
            norm.startsWith("es-") ||
            norm in CODIGOS_BCP47_LATINOS
    }

    /** `es-ES` explícito: castellano confirmado por código. */
    fun esCodigoCastellano(codigo: String?): Boolean =
        normalizarCodigo(codigo) == "es-es"

    /** BCP47 latino explícito (`es-419`, `es-MX`, …). */
    fun esCodigoLatino(codigo: String?): Boolean =
        normalizarCodigo(codigo) in CODIGOS_BCP47_LATINOS

    /** Sin idioma declarado o indeterminado (`und`, vacío…). */
    fun esCodigoIndeterminado(codigo: String?): Boolean {
        val norm = normalizarCodigo(codigo)
        return norm.isEmpty() || norm == "und" || norm == "unknown" || norm == "zxx"
    }

    fun esNombreLatino(nombre: String?): Boolean {
        if (nombre.isNullOrBlank()) return false
        if (nombre.contains(BANDERA_MEXICO)) return true
        return tokens(nombre).any { it in TOKENS_LATINOS }
    }

    fun esNombreCastellano(nombre: String?): Boolean {
        if (nombre.isNullOrBlank()) return false
        if (nombre.contains(BANDERA_ESPANA)) return true
        return tokens(nombre).any { it in TOKENS_CASTELLANO }
    }

    /**
     * Tokens en minúsculas y sin diacríticos. Se conservan los
     * guiones internos para que `es-419` y `es-es` sean un token.
     */
    fun tokens(texto: String): List<String> {
        val sinDiacriticos = Normalizer.normalize(texto, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return sinDiacriticos.lowercase()
            .split(Regex("[^a-z0-9-]+"))
            .map { it.trim('-') }
            .filter { it.isNotEmpty() }
    }
}
