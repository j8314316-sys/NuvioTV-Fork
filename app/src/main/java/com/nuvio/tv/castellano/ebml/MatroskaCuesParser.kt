package com.nuvio.tv.castellano.ebml

/**
 * Un punto del índice Cues: en qué Cluster empieza el contenido de
 * un instante dado. Las posiciones son relativas al inicio de datos
 * del Segment, como las guarda el contenedor.
 */
data class PuntoCue(
    val tiempoMs: Long,
    val posicionCluster: Long,
    val posicionRelativa: Long?,
)

/**
 * Lee el índice Cues de un Matroska sin bajarlo entero si es grande:
 * hasta [maxBytesCues] se lee completo; por encima se leen ventanas
 * en torno al 35 %, 50 % y 65 % de su tamaño —los puntos que la
 * Fase 2 muestrea— y se resincroniza buscando CuePoints válidos.
 */
class MatroskaCuesParser(
    private val maxBytesCues: Int = 256 * 1024,
    private val ventanaBytes: Int = 64 * 1024,
) {

    suspend fun leerCues(
        fuente: FuenteRangos,
        inspeccion: ResultadoInspeccion,
    ): List<PuntoCue> {
        val posicionCues = inspeccion.seekEntries[ID_CUES] ?: return emptyList()
        val offsetCues = inspeccion.segmentDataStart + posicionCues

        val cabecera = fuente.leer(offsetCues, VENTANA_CABECERA)
        if (cabecera.isEmpty()) return emptyList()
        val readerCabecera = EbmlReader(cabecera, baseOffset = offsetCues)
        val elementoCues = readerCabecera.readElementHeader() ?: return emptyList()
        if (elementoCues.id != ID_CUES) return emptyList()
        val dataSize = elementoCues.dataSize ?: return emptyList()

        val puntos = if (dataSize <= maxBytesCues) {
            val completo = leerElementoCompleto(
                fuente, offsetCues, ID_CUES, maxBytesCues,
            ) ?: return emptyList()
            parseCuePoints(
                completo.first.subReader(completo.second),
                inspeccion.escalaTimestamp,
            )
        } else {
            val datosInicio = offsetCues + elementoCues.dataStart
            val encontrados = mutableListOf<PuntoCue>()
            for (fraccion in FRACCIONES_MUESTREO) {
                val inicioVentana = datosInicio + (dataSize * fraccion).toLong()
                val ventana = fuente.leer(inicioVentana, ventanaBytes)
                encontrados += buscarCuePointsEnVentana(
                    ventana, inspeccion.escalaTimestamp,
                )
            }
            encontrados
        }

        return puntos
            .distinctBy { it.tiempoMs to it.posicionCluster }
            .sortedBy { it.tiempoMs }
    }

    /** CuePoints dentro de un elemento Cues ya en memoria. */
    private fun parseCuePoints(reader: EbmlReader, escalaTimestamp: Long): List<PuntoCue> {
        val puntos = mutableListOf<PuntoCue>()
        while (reader.hasRemaining()) {
            val element = reader.readElementHeader() ?: break
            if (element.id == ID_CUE_POINT) {
                parseCuePoint(reader.subReader(element), escalaTimestamp)
                    ?.let { puntos.add(it) }
            }
            if (!reader.skip(element)) break
        }
        return puntos
    }

    /**
     * Busca CuePoints en una ventana suelta del elemento Cues. El ID
     * es un solo byte (0xBB), así que cada candidato debe parsear
     * como CuePoint completo con tiempo y posición de Cluster.
     */
    private fun buscarCuePointsEnVentana(
        ventana: ByteArray,
        escalaTimestamp: Long,
    ): List<PuntoCue> {
        val puntos = mutableListOf<PuntoCue>()
        var indice = 0
        while (indice < ventana.size) {
            if (ventana[indice] == ID_CUE_POINT_BYTE) {
                val reader = EbmlReader(ventana.copyOfRange(indice, ventana.size))
                val element = reader.readElementHeader()
                val dataEnd = element?.dataEnd
                if (element != null && element.id == ID_CUE_POINT &&
                    dataEnd != null && dataEnd <= reader.size
                ) {
                    parseCuePoint(reader.subReader(element), escalaTimestamp)
                        ?.let { puntos.add(it) }
                }
            }
            indice++
        }
        return puntos
    }

    private fun parseCuePoint(reader: EbmlReader, escalaTimestamp: Long): PuntoCue? {
        var cueTime: Long? = null
        var posicionCluster: Long? = null
        var posicionRelativa: Long? = null

        while (reader.hasRemaining()) {
            val element = reader.readElementHeader() ?: break
            when (element.id) {
                ID_CUE_TIME -> cueTime = reader.readUint(element)
                ID_CUE_TRACK_POSITIONS -> {
                    val posicionesReader = reader.subReader(element)
                    while (posicionesReader.hasRemaining()) {
                        val campo = posicionesReader.readElementHeader() ?: break
                        when (campo.id) {
                            ID_CUE_CLUSTER_POSITION ->
                                if (posicionCluster == null) {
                                    posicionCluster = posicionesReader.readUint(campo)
                                }
                            ID_CUE_RELATIVE_POSITION ->
                                if (posicionRelativa == null) {
                                    posicionRelativa = posicionesReader.readUint(campo)
                                }
                        }
                        if (!posicionesReader.skip(campo)) break
                    }
                }
            }
            if (!reader.skip(element)) break
        }

        val tiempo = cueTime ?: return null
        val cluster = posicionCluster ?: return null
        return PuntoCue(
            tiempoMs = tiempo * escalaTimestamp / 1_000_000L,
            posicionCluster = cluster,
            posicionRelativa = posicionRelativa,
        )
    }

    companion object {
        const val ID_CUES = 0x1C53BB6BL
        private const val ID_CUE_POINT = 0xBBL
        private const val ID_CUE_POINT_BYTE: Byte = 0xBB.toByte()
        private const val ID_CUE_TIME = 0xB3L
        private const val ID_CUE_TRACK_POSITIONS = 0xB7L
        private const val ID_CUE_CLUSTER_POSITION = 0xF1L
        private const val ID_CUE_RELATIVE_POSITION = 0xF0L
        private const val VENTANA_CABECERA = 4 * 1024
        private val FRACCIONES_MUESTREO = listOf(0.35, 0.50, 0.65)
    }
}
