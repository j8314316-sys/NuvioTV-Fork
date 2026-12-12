package com.nuvio.tv.castellano

enum class CastellanoMode(val label: String) {
    SOLO_CASTELLANO("Solo Castellano"),
    PREFERIR_CASTELLANO("Preferir Castellano"),
    VOSE("VOSE (Subtitulado)"),
    DESACTIVADO("Desactivado");

    fun next(): CastellanoMode {
        val values = entries
        return values[(ordinal + 1) % values.size]
    }
}

/**
 * Modo elegido en Ajustes, en memoria para quien no puede leer el
 * flujo de preferencias de forma síncrona (el orquestador de pistas
 * vía el hook del reproductor). Lo actualiza el decorador cada vez
 * que lee los ajustes; por defecto, el mismo que en Ajustes.
 */
object CastellanoModeActual {
    @Volatile
    var modo: CastellanoMode = CastellanoMode.SOLO_CASTELLANO
}

enum class NivelConfianzaCastellano {
    CONFIRMADO,
    DEDUCIDO,
    AMBIGUO,
    NO_CASTELLANO
}

data class ClasificacionCastellano(
    val nivel: NivelConfianzaCastellano,
    val esDualOMulti: Boolean = false,
    val esAnime: Boolean = false,
    val esVose: Boolean = false,
    val descartadoPorLatino: Boolean = false,
    val motivo: String = ""
)
