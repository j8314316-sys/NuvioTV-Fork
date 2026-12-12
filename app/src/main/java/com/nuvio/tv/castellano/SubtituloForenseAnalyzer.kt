package com.nuvio.tv.castellano

/**
 * Resultado del proxy de subtítulos (Fase 2): puntuación con
 * evidencia, para poder medir en dispositivo cuántas muestras
 * resuelve y con qué margen.
 */
data class ResultadoProxySubtitulos(
    /** Diferencia ponderada: >0 peninsular, <0 latino. */
    val puntuacion: Int,
    val puntosPeninsulares: Int,
    val puntosLatinos: Int,
    val lineasAnalizadas: Int,
    val marcadoresPeninsulares: Int,
    val marcadoresLatinos: Int,
) {
    enum class Tendencia { PENINSULAR, LATINO, INDETERMINADO }

    /**
     * Solo opina con evidencia suficiente y ventaja clara: al menos
     * [UMBRAL_PUNTOS] puntos y 3:1 sobre el bando contrario. La
     * correlación subtítulos-audio no está validada y los remuxes
     * híbridos existen, así que el listón es alto a propósito.
     */
    val tendencia: Tendencia
        get() = when {
            puntosPeninsulares >= UMBRAL_PUNTOS &&
                puntosPeninsulares >= 3 * puntosLatinos -> Tendencia.PENINSULAR
            puntosLatinos >= UMBRAL_PUNTOS &&
                puntosLatinos >= 3 * puntosPeninsulares -> Tendencia.LATINO
            else -> Tendencia.INDETERMINADO
        }

    companion object {
        const val UMBRAL_PUNTOS = 12
    }
}

/**
 * Puntúa si el diálogo de una pista de subtítulos en español parece
 * peninsular o latinoamericano. Dos pasadas: una con acentos para
 * morfología verbal (`hacéis`, `tenés`), otra normalizada para
 * léxico. Los marcadores ambiguos (`ustedes` a secas, `pasta`,
 * `piso`) no puntúan o puntúan poco: también existen en España.
 */
object SubtituloForenseAnalyzer {

    fun analizar(
        lineasDialogo: List<String>,
        lineasCreditos: List<String> = emptyList(),
    ): ResultadoProxySubtitulos {
        val dialogoConAcentos = lineasDialogo.joinToString("\n").lowercase()
        val dialogoNormalizado = normalizar(lineasDialogo)
        val creditosNormalizados = normalizar(lineasCreditos)

        var puntosEs = 0
        var puntosLat = 0
        var marcadoresEs = 0
        var marcadoresLat = 0

        fun sumarEs(ocurrencias: Int, peso: Int) {
            val contadas = minOf(ocurrencias, MAX_OCURRENCIAS_POR_MARCADOR)
            marcadoresEs += contadas
            puntosEs += contadas * peso
        }

        fun sumarLat(ocurrencias: Int, peso: Int) {
            val contadas = minOf(ocurrencias, MAX_OCURRENCIAS_POR_MARCADOR)
            marcadoresLat += contadas
            puntosLat += contadas * peso
        }

        // Morfología peninsular: vosotros y sus desinencias verbales.
        val vosotros = REGEX_VOSOTROS.findAll(dialogoConAcentos).count()
        sumarEs(vosotros, PESO_MORFOLOGIA)
        val desinencias = REGEX_DESINENCIAS_ES.findAll(dialogoConAcentos)
            .count { it.value !in EXCEPCIONES_DESINENCIA }
        sumarEs(desinencias, PESO_MORFOLOGIA)
        sumarEs(REGEX_PRONOMBRE_OS.findAll(dialogoConAcentos).count(), PESO_PRONOMBRE_OS)

        // Voseo: morfología latinoamericana inequívoca.
        sumarLat(REGEX_VOSEO.findAll(dialogoConAcentos).count(), PESO_MORFOLOGIA)

        // Léxico diferencial, sobre texto normalizado por tokens.
        sumarEs(contarTokens(dialogoNormalizado, LEXICO_ES), PESO_LEXICO)
        sumarEs(contarTokens(dialogoNormalizado, LEXICO_ES_DEBIL), PESO_LEXICO_DEBIL)
        sumarLat(contarTokens(dialogoNormalizado, LEXICO_LAT), PESO_LEXICO)
        sumarLat(contarTokens(dialogoNormalizado, LEXICO_LAT_DEBIL), PESO_LEXICO_DEBIL)
        sumarLat(
            FRASES_LAT.count { frase -> dialogoNormalizado.contains(" $frase ") },
            PESO_LEXICO,
        )

        // Ustedes sistemático sin ningún vosotros en una muestra con
        // diálogo suficiente sugiere edición latinoamericana, pero
        // también es formal peninsular: suma una sola vez y poco.
        val ustedes = contarTokens(dialogoNormalizado, setOf("ustedes"))
        if (ustedes >= 3 && vosotros == 0 && desinencias == 0 &&
            lineasDialogo.size >= 20
        ) {
            sumarLat(1, PESO_USTEDES_SISTEMATICO)
        }

        // Créditos de estudio de doblaje: la señal más directa.
        sumarEs(
            ESTUDIOS_ES.count { creditosNormalizados.contains(" $it ") },
            PESO_ESTUDIO,
        )
        sumarLat(
            ESTUDIOS_LAT.count { creditosNormalizados.contains(" $it ") },
            PESO_ESTUDIO,
        )
        return ResultadoProxySubtitulos(
            puntuacion = puntosEs - puntosLat,
            puntosPeninsulares = puntosEs,
            puntosLatinos = puntosLat,
            lineasAnalizadas = lineasDialogo.size,
            marcadoresPeninsulares = marcadoresEs,
            marcadoresLatinos = marcadoresLat,
        )
    }

    /** Texto como secuencia de tokens normalizados entre espacios. */
    private fun normalizar(lineas: List<String>): String =
        " " + lineas.flatMap { MarcadoresIdioma.tokens(it) }.joinToString(" ") + " "

    private fun contarTokens(textoNormalizado: String, lexicon: Set<String>): Int =
        textoNormalizado.split(' ').count { it in lexicon }

    private const val PESO_MORFOLOGIA = 4
    private const val PESO_PRONOMBRE_OS = 3
    private const val PESO_LEXICO = 2
    private const val PESO_LEXICO_DEBIL = 1
    private const val PESO_USTEDES_SISTEMATICO = 4
    private const val PESO_ESTUDIO = 8
    private const val MAX_OCURRENCIAS_POR_MARCADOR = 10

    private val REGEX_VOSOTROS = Regex(
        """\b(vosotros|vosotras|vuestro|vuestra|vuestros|vuestras)\b""",
    )

    // Desinencias de vosotros con acento: hacéis, miráis, venís,
    // cantasteis. Sin acento no cuentan (seis, veis son otra cosa).
    private val REGEX_DESINENCIAS_ES = Regex(
        """\b[a-záéíóúñ]+(áis|éis|ís|asteis|isteis|abais|íais)\b""",
    )
    private val EXCEPCIONES_DESINENCIA = setOf("país", "anís")

    private val REGEX_PRONOMBRE_OS = Regex("""\bos\s+[a-záéíóúñ]+\b""")

    private val REGEX_VOSEO = Regex(
        """\b(tenés|querés|podés|sabés|venís|mir[áa]|vení|decime|andá|""" +
            """salí|fijate|esperá|escuchá|sentate|quedate|apurate)\b""",
    )

    private val LEXICO_ES = setOf(
        "ordenador", "coche", "movil", "joder", "hostia", "ostia",
        "gilipollas", "curro", "currar", "zapatillas", "grifo",
    )
    private val LEXICO_ES_DEBIL = setOf("tio", "tia", "cabron", "venga", "vale")

    private val LEXICO_LAT = setOf(
        "wey", "guey", "boludo", "boluda", "chamba", "celular",
        "computadora", "platicar", "ahorita", "chamaco", "pinche",
        "chido", "pibe", "laburo", "guita", "quilombo",
    )
    private val LEXICO_LAT_DEBIL = setOf("carro", "morro", "chevere", "plata")
    private val FRASES_LAT = listOf("no manches", "que onda", "a poco")

    private val ESTUDIOS_ES = listOf(
        "tecnison", "soundub", "sdi media madrid", "sdi media spain",
        "deluxe spain", "sonoblok", "doppler", "abaira",
    )
    private val ESTUDIOS_LAT = listOf(
        "candiani", "sdi media mexico", "new art dub",
    )
}
