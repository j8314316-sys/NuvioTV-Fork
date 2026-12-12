package com.nuvio.tv.castellano

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi

/**
 * Capa 4: Gestión de subtítulos forzados cuando el audio activo es Castellano.
 */
@OptIn(UnstableApi::class)
object SubtitulosCastellano {

    private val MARCADORES_FORZADOS = listOf("forzados", "forzado", "forced", "carteles")

    fun esSubtituloForzadoCastellano(format: Format): Boolean {
        val esEspanol = AudioCastellano.esCodigoEspanol(format.language)
        if (!esEspanol) return false
        if ((format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) return true
        val label = format.label?.lowercase().orEmpty()
        return MARCADORES_FORZADOS.any { label.contains(it) }
    }

    fun aplicarSubtitulosForzados(player: Player, tracks: Tracks, audioEsEspanol: Boolean = true) {
        if (!audioEsEspanol) {
            // Audio activo en inglés/japonés (VOSE): activar subtítulos completos en español (es-ES / spa)
            var mejorGroup: Tracks.Group? = null
            var mejorIndex = -1
            for (trackGroup in tracks.groups) {
                if (trackGroup.type != C.TRACK_TYPE_TEXT) continue
                for (i in 0 until trackGroup.length) {
                    val format = trackGroup.getTrackFormat(i)
                    if (AudioCastellano.esCodigoEspanol(format.language) &&
                        !AudioCastellano.esPistaLatina(format) &&
                        !esSubtituloForzadoCastellano(format)
                    ) {
                        mejorGroup = trackGroup
                        mejorIndex = i
                        break
                    }
                }
                if (mejorGroup != null) break
            }
            if (mejorGroup != null && mejorIndex >= 0) {
                val override = TrackSelectionOverride(mejorGroup.mediaTrackGroup, mejorIndex)
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .addOverride(override)
                    .build()
            }
            return
        }

        for (trackGroup in tracks.groups) {
            if (trackGroup.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until trackGroup.length) {
                val format = trackGroup.getTrackFormat(i)
                if (esSubtituloForzadoCastellano(format)) {
                    val override = TrackSelectionOverride(trackGroup.mediaTrackGroup, i)
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .addOverride(override)
                        .build()
                    return
                }
            }
        }

        // Si no hay subtítulos forzados, desactivar subtítulos completos de diálogos
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }
}
