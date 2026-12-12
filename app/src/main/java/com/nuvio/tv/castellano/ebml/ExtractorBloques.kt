package com.nuvio.tv.castellano.ebml

/** Un frame extraído de un bloque Matroska. */
class FramePista(
    val numeroPista: Int,
    /** Timecode relativo al Timestamp del Cluster, en unidades de la escala. */
    val tiempoRelativo: Int,
    val datos: ByteArray,
)

/**
 * Extrae los frames de una pista de una ventana de Cluster ya en
 * memoria, saltando los bloques de las demás pistas por tamaño sin
 * copiarlos. La ventana puede empezar en la cabecera del Cluster o
 * directamente en un bloque (posición relativa de un CuePoint).
 *
 * Si un bloque se sale de la ventana no se puede saltar y la
 * extracción se detiene ahí: lo ya recogido sigue valiendo.
 */
object ExtractorBloques {

    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_SIMPLE_BLOCK = 0xA3L
    private const val ID_BLOCK_GROUP = 0xA0L
    private const val ID_BLOCK = 0xA1L

    fun extraer(
        ventana: ByteArray,
        numeroPista: Int,
        maxFrames: Int = 200,
        maxBytesFrame: Int = 64 * 1024,
    ): List<FramePista> {
        val frames = mutableListOf<FramePista>()
        val reader = EbmlReader(ventana)
        val primero = reader.readElementHeader() ?: return frames
        val clusterReader = if (primero.id == ID_CLUSTER) {
            reader.subReader(primero)
        } else {
            reader.seekTo(0)
            reader
        }
        extraerDeCluster(clusterReader, numeroPista, maxFrames, maxBytesFrame, frames)
        return frames
    }

    private fun extraerDeCluster(
        reader: EbmlReader,
        numeroPista: Int,
        maxFrames: Int,
        maxBytesFrame: Int,
        frames: MutableList<FramePista>,
    ) {
        while (reader.hasRemaining() && frames.size < maxFrames) {
            val element = reader.readElementHeader() ?: break
            when (element.id) {
                ID_SIMPLE_BLOCK -> {
                    val payload = reader.readBytes(element) ?: break
                    frames += parseBloque(payload, numeroPista, maxBytesFrame)
                }
                ID_BLOCK_GROUP -> {
                    val grupoReader = reader.subReader(element)
                    while (grupoReader.hasRemaining()) {
                        val campo = grupoReader.readElementHeader() ?: break
                        if (campo.id == ID_BLOCK) {
                            grupoReader.readBytes(campo)?.let { payload ->
                                frames += parseBloque(payload, numeroPista, maxBytesFrame)
                            }
                        }
                        if (!grupoReader.skip(campo)) break
                    }
                }
                else -> Unit // Timestamp, Position, SilentTracks…: se saltan.
            }
            if (!reader.skip(element)) break
        }
    }

    /**
     * Cabecera de bloque: número de pista (vint), timecode int16,
     * flags y, si hay lacing, conteo y tamaños de cada frame.
     */
    private fun parseBloque(
        payload: ByteArray,
        numeroPistaBuscada: Int,
        maxBytesFrame: Int,
    ): List<FramePista> {
        if (payload.size < 4) return emptyList()
        val longitudPista = longitudVint(payload[0]) ?: return emptyList()
        if (payload.size < longitudPista + 3) return emptyList()
        var numeroPista = (payload[0].toInt() and (0xFF shr longitudPista))
        for (i in 1 until longitudPista) {
            numeroPista = (numeroPista shl 8) or (payload[i].toInt() and 0xFF)
        }
        if (numeroPista != numeroPistaBuscada) return emptyList()

        val tiempoRelativo = ((payload[longitudPista].toInt() and 0xFF) shl 8) or
            (payload[longitudPista + 1].toInt() and 0xFF)
        val tiempoConSigno = tiempoRelativo.toShort().toInt()
        val flags = payload[longitudPista + 2].toInt() and 0xFF
        var pos = longitudPista + 3

        val tipoLacing = (flags shr 1) and 0x03
        if (tipoLacing == 0) {
            val datos = payload.copyOfRange(pos, payload.size)
            return if (datos.size <= maxBytesFrame) {
                listOf(FramePista(numeroPista, tiempoConSigno, datos))
            } else {
                emptyList()
            }
        }

        if (pos >= payload.size) return emptyList()
        val numFrames = (payload[pos].toInt() and 0xFF) + 1
        pos++

        val tamanos = mutableListOf<Int>()
        when (tipoLacing) {
            1 -> { // Xiph: suma de bytes, 255 sigue.
                repeat(numFrames - 1) {
                    var tamano = 0
                    while (true) {
                        if (pos >= payload.size) return emptyList()
                        val b = payload[pos].toInt() and 0xFF
                        pos++
                        tamano += b
                        if (b < 255) break
                    }
                    tamanos.add(tamano)
                }
            }
            2 -> { // Fijo: todos los frames miden lo mismo.
                val restante = payload.size - pos
                if (restante % numFrames != 0) return emptyList()
                repeat(numFrames - 1) { tamanos.add(restante / numFrames) }
            }
            3 -> { // EBML: primer tamaño vint, resto diferencias con signo.
                val primero = leerVint(payload, pos) ?: return emptyList()
                tamanos.add(primero.first)
                pos = primero.second
                var anterior = primero.first
                repeat(numFrames - 2) {
                    val diferencia = leerVintConSigno(payload, pos) ?: return emptyList()
                    val tamano = anterior + diferencia.first
                    if (tamano < 0) return emptyList()
                    tamanos.add(tamano)
                    anterior = tamano
                    pos = diferencia.second
                }
            }
        }

        val ultimo = payload.size - pos - tamanos.sum()
        if (ultimo < 0) return emptyList()
        tamanos.add(ultimo)

        val frames = mutableListOf<FramePista>()
        var inicio = pos
        for (tamano in tamanos) {
            if (tamano <= maxBytesFrame && inicio + tamano <= payload.size) {
                frames.add(
                    FramePista(
                        numeroPista,
                        tiempoConSigno,
                        payload.copyOfRange(inicio, inicio + tamano),
                    ),
                )
            }
            inicio += tamano
        }
        return frames
    }

    private fun longitudVint(primerByte: Byte): Int? {
        val valor = primerByte.toInt() and 0xFF
        if (valor == 0) return null
        var mascara = 0x80
        var longitud = 1
        while (valor and mascara == 0) {
            mascara = mascara shr 1
            longitud++
        }
        return longitud
    }

    /** Vint sin signo sin bit marcador; devuelve valor y nueva posición. */
    private fun leerVint(payload: ByteArray, pos: Int): Pair<Int, Int>? {
        if (pos >= payload.size) return null
        val longitud = longitudVint(payload[pos]) ?: return null
        if (pos + longitud > payload.size) return null
        var valor = payload[pos].toInt() and (0xFF shr longitud)
        for (i in 1 until longitud) {
            valor = (valor shl 8) or (payload[pos + i].toInt() and 0xFF)
        }
        return valor to (pos + longitud)
    }

    /** Vint con signo (diferencias de lacing EBML). */
    private fun leerVintConSigno(payload: ByteArray, pos: Int): Pair<Int, Int>? {
        if (pos >= payload.size) return null
        val longitud = longitudVint(payload[pos]) ?: return null
        val (valor, nuevaPos) = leerVint(payload, pos) ?: return null
        val sesgo = (1 shl (7 * longitud - 1)) - 1
        return (valor - sesgo) to nuevaPos
    }
}
