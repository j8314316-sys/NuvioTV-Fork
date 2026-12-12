package com.nuvio.tv.castellano

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi

/**
 * Orquestador externo desacoplado ([Player.Listener]) para Media3 / ExoPlayer.
 * Respeta el motor Auto-Surround / Passthrough propio del fork aplicando únicamente
 * [TrackSelectionOverride] sobre el grupo/índice de pista seleccionado.
 */
@OptIn(UnstableApi::class)
class CastellanoTrackOrchestrator(
    private val player: Player,
    private val modeProvider: () -> CastellanoMode
) : Player.Listener {

    private var appliedForCurrentTracks = false

    init {
        // El hook crea un orquestador por stream y nunca retira el
        // anterior: sin esto se acumulan listeners peleando por la
        // pista. Al crear uno nuevo, fuera el anterior de ese player.
        synchronized(registro) {
            registro.put(player, this)?.let { anterior ->
                if (anterior !== this) player.removeListener(anterior)
            }
        }
    }

    override fun onTracksChanged(tracks: Tracks) {
        val mode = modeProvider()
        if (mode == CastellanoMode.DESACTIVADO) return
        if (mode == CastellanoMode.VOSE) {
            if (!appliedForCurrentTracks) {
                SubtitulosCastellano.aplicarSubtitulosForzados(player, tracks, audioEsEspanol = false)
                appliedForCurrentTracks = true
            }
            return
        }
        if (appliedForCurrentTracks) return

        val spanishTracks = mutableListOf<Triple<Tracks.Group, Int, androidx.media3.common.Format>>()
        for (trackGroup in tracks.groups) {
            if (trackGroup.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until trackGroup.length) {
                val format = trackGroup.getTrackFormat(i)
                // Comentarios y audiodescripción no son audio principal.
                if (AudioCastellano.esCodigoEspanol(format.language) &&
                    !AudioCastellano.esComentarioODescriptiva(format)
                ) {
                    spanishTracks.add(Triple(trackGroup, i, format))
                }
            }
        }

        if (spanishTracks.isEmpty()) {
            // Si ya hay pistas de audio y ninguna es español principal,
            // es un archivo VOSE de facto: subtítulos completos.
            if (tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }) {
                SubtitulosCastellano.aplicarSubtitulosForzados(
                    player, tracks, audioEsEspanol = false,
                )
                appliedForCurrentTracks = true
            }
            return
        }

        // Entre candidatas equivalentes, la de más canales.
        fun elegir(candidatas: List<Triple<Tracks.Group, Int, androidx.media3.common.Format>>) =
            candidatas.maxByOrNull { (_, _, fmt) -> fmt.channelCount }

        // 1. Pista con marcador explícito de Castellano (incluye es-ES)
        var selected = elegir(spanishTracks.filter { (_, _, fmt) ->
            AudioCastellano.esPistaCastellanoConfirmada(fmt)
        })

        // 2. Deducción Multi-Spanish: si hay >= 2 pistas spa/es y alguna es explícitamente latina,
        // la(s) no latina(s) se deducen como Castellano.
        if (selected == null && spanishTracks.size >= 2) {
            val hasExplicitLatino = spanishTracks.any { (_, _, fmt) -> AudioCastellano.esPistaLatina(fmt) }
            if (hasExplicitLatino) {
                selected = elegir(spanishTracks.filter { (_, _, fmt) ->
                    !AudioCastellano.esPistaLatina(fmt)
                })
            }
        }

        // 3. Fallback: pista spa/es que no sea latina
        if (selected == null) {
            selected = elegir(spanishTracks.filter { (_, _, fmt) ->
                AudioCastellano.esPistaCastellanoValida(fmt)
            })
        }

        if (selected != null) {
            val (group, index, format) = selected
            val label = EtiquetaPista.formatearEtiquetaAudio(format)
            Log.d(TAG, "TrackSelectionOverride -> $label")
            val override = TrackSelectionOverride(group.mediaTrackGroup, index)
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .addOverride(override)
                .build()
            appliedForCurrentTracks = true
            SubtitulosCastellano.aplicarSubtitulosForzados(player, tracks, audioEsEspanol = true)
        } else {
            // Audio activo no es español (ej. inglés/japonés): activar subtítulos completos en español
            SubtitulosCastellano.aplicarSubtitulosForzados(player, tracks, audioEsEspanol = false)
            appliedForCurrentTracks = true
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        appliedForCurrentTracks = false
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
            appliedForCurrentTracks = false
        }
    }

    companion object {
        private const val TAG = "CastellanoOrchestrator"
    }

    companion object {
        private val registro =
            java.util.WeakHashMap<Player, CastellanoTrackOrchestrator>()
    }
}
