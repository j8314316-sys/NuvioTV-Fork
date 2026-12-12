package com.nuvio.tv.castellano

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi

/**
 * Capa 4: Validación de pistas de audio en ExoPlayer (Media3) para Castellano.
 *
 * La interpretación de códigos y nombres vive en [MarcadoresIdioma],
 * compartida con la deducción de veredicto del contenedor (Fase 1).
 */
@OptIn(UnstableApi::class)
object AudioCastellano {

    fun esCodigoEspanol(language: String?): Boolean =
        MarcadoresIdioma.esCodigoEspanol(language)

    fun esPistaLatina(format: Format): Boolean {
        if (!esCodigoEspanol(format.language)) return false
        if (MarcadoresIdioma.esCodigoLatino(format.language)) return true
        if (MarcadoresIdioma.esCodigoCastellano(format.language)) return false
        return MarcadoresIdioma.esNombreLatino(format.label)
    }

    fun esPistaCastellanoConfirmada(format: Format): Boolean {
        if (!esCodigoEspanol(format.language)) return false
        if (esPistaLatina(format)) return false
        return MarcadoresIdioma.esCodigoCastellano(format.language) ||
            MarcadoresIdioma.esNombreCastellano(format.label)
    }

    fun esPistaCastellanoValida(format: Format): Boolean {
        if (!esCodigoEspanol(format.language)) return false
        return !esPistaLatina(format)
    }

    /**
     * Pista de comentarios o audiodescripción: no es audio principal
     * y nunca debe seleccionarse como castellano, aunque esté en
     * español. Se detecta por rol Media3 o por la etiqueta.
     */
    fun esComentarioODescriptiva(format: Format): Boolean {
        if ((format.roleFlags and C.ROLE_FLAG_COMMENTARY) != 0) return true
        if ((format.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO) != 0) return true
        val tokens = MarcadoresIdioma.tokens(format.label.orEmpty())
        return tokens.any {
            it == "comentario" || it == "comentarios" || it == "commentary" ||
                it == "audiodescripcion" || it == "descriptiva" || it == "descriptive"
        }
    }

    fun todasSonLatinas(tracks: Tracks): Boolean {
        var tieneEspanol = false
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                if (esCodigoEspanol(format.language)) {
                    tieneEspanol = true
                    if (!esPistaLatina(format)) return false
                }
            }
        }
        return tieneEspanol
    }
}
