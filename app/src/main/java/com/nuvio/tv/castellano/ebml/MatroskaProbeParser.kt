package com.nuvio.tv.castellano.ebml

import com.nuvio.tv.castellano.InventarioContenedor
import com.nuvio.tv.castellano.PistaContenedor
import com.nuvio.tv.castellano.TipoPista

/**
 * Fuente de rangos de bytes de un archivo remoto o local.
 *
 * La capa de red (siguiente paso de la Fase 1) la implementará con
 * peticiones HTTP Range y presupuesto de bytes; los tests usan una
 * fuente en memoria. [leer] devuelve como máximo [longitud] bytes
 * desde [inicio], y menos si el archivo se acaba antes.
 */
interface FuenteRangos {
    /** Tamaño total del archivo, si se conoce. */
    val tamanoTotal: Long?

    suspend fun leer(inicio: Long, longitud: Int): ByteArray
}

/**
 * Inspección completa: inventario más lo que la Fase 2 necesita para
 * seguir navegando el archivo sin releer la cabecera.
 */
data class ResultadoInspeccion(
    val inventario: InventarioContenedor,
    /** ID de elemento -> posición relativa al inicio de datos del Segment. */
    val seekEntries: Map<Long, Long>,
    val segmentDataStart: Long,
    val duracionMs: Long?,
    val escalaTimestamp: Long,
)

/**
 * Probing quirúrgico de un contenedor Matroska/WebM: lee la cabecera
 * EBML, sigue el SeekHead hasta Tracks (y Tags) estén donde estén, y
 * devuelve el inventario de pistas sin descargar datos de vídeo.
 *
 * Devuelve `null` ante cualquier problema —no es Matroska, red,
 * truncado, elementos desmesurados— para que el llamador lo trate
 * como no concluyente y siga con la clasificación por metadatos.
 */
class MatroskaProbeParser(
    private val ventanaInicialBytes: Int = 64 * 1024,
    private val ventanaFinalBytes: Int = 256 * 1024,
    private val maxBytesElemento: Int = 256 * 1024,
) {

    suspend fun inspeccionar(fuente: FuenteRangos): InventarioContenedor? =
        inspeccionarDetallado(fuente)?.inventario

    suspend fun inspeccionarDetallado(fuente: FuenteRangos): ResultadoInspeccion? {
        val cabecera = fuente.leer(0L, ventanaInicialBytes)
        if (cabecera.size < MIN_BYTES_CABECERA) return null

        val reader = EbmlReader(cabecera)
        val ebml = reader.readElementHeader() ?: return null
        if (ebml.id != ID_EBML || !reader.skip(ebml)) return null

        val segment = reader.readElementHeader() ?: return null
        if (segment.id != ID_SEGMENT) return null
        val segmentDataStart = segment.dataStart.toLong()

        var seekEntries: Map<Long, Long> = emptyMap()
        var pistas: List<PistaContenedor>? = null
        var etiquetas: Map<Long, Map<String, String>> = emptyMap()
        // Offsets absolutos de elementos que empiezan en la ventana
        // inicial pero no caben enteros en ella: se leen aparte en
        // vez de parsear un inventario parcial que podría engañar.
        var seekHeadOffset: Long? = null
        var tracksOffset: Long? = null
        var tagsOffset: Long? = null
        var infoOffset: Long? = null
        var duracionMs: Long? = null
        var escalaTimestamp: Long = ESCALA_TIMESTAMP_POR_DEFECTO

        val segmentReader = reader.subReader(segment)
        while (segmentReader.hasRemaining()) {
            val elementStart = segmentReader.position
            val element = segmentReader.readElementHeader() ?: break
            val dataEnd = element.dataEnd
            val completoEnVentana = dataEnd != null && dataEnd <= segmentReader.size
            when (element.id) {
                ID_SEEK_HEAD -> if (completoEnVentana) {
                    seekEntries = parseSeekHead(segmentReader.subReader(element))
                } else {
                    seekHeadOffset = segmentReader.baseOffset + elementStart
                }
                ID_TRACKS -> if (completoEnVentana) {
                    pistas = parseTracks(segmentReader.subReader(element))
                } else {
                    tracksOffset = segmentReader.baseOffset + elementStart
                }
                ID_TAGS -> if (completoEnVentana) {
                    etiquetas = parseTags(segmentReader.subReader(element))
                } else {
                    tagsOffset = segmentReader.baseOffset + elementStart
                }
                ID_INFO -> if (completoEnVentana) {
                    val info = parseInfo(segmentReader.subReader(element))
                    duracionMs = info.first
                    escalaTimestamp = info.second
                } else {
                    infoOffset = segmentReader.baseOffset + elementStart
                }
                ID_CLUSTER -> break
                else -> Unit // Chapters, Void, CRC-32…: se saltan.
            }
            if (!segmentReader.skip(element)) break
            if (segmentReader.position <= elementStart) break
            if (pistas != null && etiquetas.isNotEmpty() && duracionMs != null) break
        }

        if (seekEntries.isEmpty() && seekHeadOffset != null) {
            seekEntries = leerElementoRemoto(fuente, seekHeadOffset, ID_SEEK_HEAD)
                ?.let { (remoteReader, element) -> parseSeekHead(remoteReader.subReader(element)) }
                ?: emptyMap()
        }
        if (pistas == null) {
            val offset = tracksOffset ?: seekEntries[ID_TRACKS]?.let { segmentDataStart + it }
            if (offset != null) {
                pistas = leerElementoRemoto(fuente, offset, ID_TRACKS)
                    ?.let { (remoteReader, element) -> parseTracks(remoteReader.subReader(element)) }
            }
        }
        if (etiquetas.isEmpty()) {
            val offset = tagsOffset ?: seekEntries[ID_TAGS]?.let { segmentDataStart + it }
            if (offset != null) {
                etiquetas = leerElementoRemoto(fuente, offset, ID_TAGS)
                    ?.let { (remoteReader, element) -> parseTags(remoteReader.subReader(element)) }
                    ?: emptyMap()
            }
        }
        if (duracionMs == null) {
            val offset = infoOffset ?: seekEntries[ID_INFO]?.let { segmentDataStart + it }
            if (offset != null) {
                leerElementoRemoto(fuente, offset, ID_INFO)
                    ?.let { (remoteReader, element) -> parseInfo(remoteReader.subReader(element)) }
                    ?.let { info ->
                        duracionMs = info.first
                        escalaTimestamp = info.second
                    }
            }
        }
        if (pistas == null) {
            pistas = buscarTracksAlFinal(fuente, cabecera.size)
        }

        val inventario = pistas ?: return null
        return ResultadoInspeccion(
            inventario = InventarioContenedor(
                pistas = inventario,
                etiquetasPorPistaUid = etiquetas,
            ),
            seekEntries = seekEntries,
            segmentDataStart = segmentDataStart,
            duracionMs = duracionMs,
            escalaTimestamp = escalaTimestamp,
        )
    }

    private suspend fun leerElementoRemoto(
        fuente: FuenteRangos,
        offsetAbsoluto: Long,
        idEsperado: Long,
    ): Pair<EbmlReader, EbmlReader.Element>? =
        leerElementoCompleto(fuente, offsetAbsoluto, idEsperado, maxBytesElemento)

    /**
     * Último recurso sin SeekHead: buscar un elemento Tracks válido
     * en la ventana final del archivo. Cada candidato debe parsear
     * como inventario real, para no confundir bytes del Cluster.
     */
    private suspend fun buscarTracksAlFinal(
        fuente: FuenteRangos,
        bytesYaLeidos: Int,
    ): List<PistaContenedor>? {
        val total = fuente.tamanoTotal ?: return null
        if (total <= bytesYaLeidos) return null
        val tamanoVentana = minOf(ventanaFinalBytes.toLong(), total).toInt()
        val inicioVentana = total - tamanoVentana
        val ventana = fuente.leer(inicioVentana, tamanoVentana)

        var indice = indexOfTracksId(ventana, from = 0)
        while (indice >= 0) {
            val reader = EbmlReader(
                bytes = ventana.copyOfRange(indice, ventana.size),
                baseOffset = inicioVentana + indice,
            )
            val element = reader.readElementHeader()
            if (element != null && element.id == ID_TRACKS) {
                val dataSize = element.dataSize
                val dataEnd = element.dataEnd
                if (dataSize != null && dataSize <= maxBytesElemento &&
                    dataEnd != null && dataEnd <= reader.size
                ) {
                    val pistas = parseTracks(reader.subReader(element))
                    if (pistas != null && pistas.any {
                            it.tipo == TipoPista.AUDIO || it.tipo == TipoPista.VIDEO
                        }
                    ) {
                        return pistas
                    }
                }
            }
            indice = indexOfTracksId(ventana, from = indice + 1)
        }
        return null
    }

    private fun indexOfTracksId(bytes: ByteArray, from: Int): Int {
        val patron = ID_TRACKS_BYTES
        if (bytes.size < patron.size) return -1
        for (i in from..bytes.size - patron.size) {
            var coincide = true
            for (j in patron.indices) {
                if (bytes[i + j] != patron[j]) {
                    coincide = false
                    break
                }
            }
            if (coincide) return i
        }
        return -1
    }

    /** Info: duración en ms y escala de timestamp. */
    private fun parseInfo(reader: EbmlReader): Pair<Long?, Long> {
        var escala = ESCALA_TIMESTAMP_POR_DEFECTO
        var duracionUnidades: Double? = null
        while (reader.hasRemaining()) {
            val element = reader.readElementHeader() ?: break
            when (element.id) {
                ID_TIMESTAMP_SCALE -> reader.readUint(element)?.takeIf { it > 0 }
                    ?.let { escala = it }
                ID_DURATION -> duracionUnidades = reader.readFloat(element)
            }
            if (!reader.skip(element)) break
        }
        val duracionMs = duracionUnidades?.let { (it * escala / 1_000_000.0).toLong() }
        return duracionMs to escala
    }

    /** SeekHead: mapa de ID de elemento a posición relativa al Segment. */
    private fun parseSeekHead(reader: EbmlReader): Map<Long, Long> {
        val entries = mutableMapOf<Long, Long>()
        while (reader.hasRemaining()) {
            val element = reader.readElementHeader() ?: break
            if (element.id == ID_SEEK) {
                val seekReader = reader.subReader(element)
                var seekId: Long? = null
                var seekPosition: Long? = null
                while (seekReader.hasRemaining()) {
                    val campo = seekReader.readElementHeader() ?: break
                    when (campo.id) {
                        ID_SEEK_ID -> seekId = seekReader.readBytes(campo)
                            ?.takeIf { it.size in 1..4 }
                            ?.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
                        ID_SEEK_POSITION -> seekPosition = seekReader.readUint(campo)
                    }
                    if (!seekReader.skip(campo)) break
                }
                if (seekId != null && seekPosition != null) {
                    entries.putIfAbsent(seekId, seekPosition)
                }
            }
            if (!reader.skip(element)) break
        }
        return entries
    }

    private fun parseTracks(reader: EbmlReader): List<PistaContenedor>? {
        val pistas = mutableListOf<PistaContenedor>()
        while (reader.hasRemaining() && pistas.size < MAX_PISTAS) {
            val element = reader.readElementHeader() ?: break
            if (element.id == ID_TRACK_ENTRY) {
                parseTrackEntry(reader.subReader(element))?.let { pistas.add(it) }
            }
            if (!reader.skip(element)) break
        }
        return pistas.takeIf { it.isNotEmpty() }
    }

    private fun parseTrackEntry(reader: EbmlReader): PistaContenedor? {
        var numero: Int? = null
        var uid: Long? = null
        var tipo: TipoPista? = null
        var codecId: String? = null
        var nombre: String? = null
        var idioma: String? = null
        var idiomaBcp47: String? = null
        var esDefault = true // Valor por defecto de FlagDefault en la especificación.
        var esForzada = false
        var esOriginal = false
        var esComentario = false
        var canales: Int? = null
        var compresionZlib = false

        while (reader.hasRemaining()) {
            val element = reader.readElementHeader() ?: break
            when (element.id) {
                ID_TRACK_NUMBER -> numero = reader.readUint(element)?.toInt()
                ID_TRACK_UID -> uid = reader.readUint(element)
                ID_TRACK_TYPE -> tipo = when (reader.readUint(element)) {
                    1L -> TipoPista.VIDEO
                    2L -> TipoPista.AUDIO
                    17L -> TipoPista.SUBTITULOS
                    null -> null
                    else -> TipoPista.OTRO
                }
                ID_FLAG_DEFAULT -> esDefault = reader.readUint(element) != 0L
                ID_FLAG_FORCED -> esForzada = reader.readUint(element) != 0L
                ID_FLAG_ORIGINAL -> esOriginal = reader.readUint(element) != 0L
                ID_FLAG_COMMENTARY -> esComentario = reader.readUint(element) != 0L
                ID_NAME -> nombre = reader.readString(element)
                ID_LANGUAGE -> idioma = reader.readString(element)
                ID_LANGUAGE_BCP47 -> idiomaBcp47 = reader.readString(element)
                ID_CODEC_ID -> codecId = reader.readString(element)
                ID_CONTENT_ENCODINGS -> {
                    if (esCompresionZlib(reader.subReader(element))) {
                        compresionZlib = true
                    }
                }
                ID_AUDIO -> {
                    val audioReader = reader.subReader(element)
                    while (audioReader.hasRemaining()) {
                        val campoAudio = audioReader.readElementHeader() ?: break
                        if (campoAudio.id == ID_CHANNELS) {
                            canales = audioReader.readUint(campoAudio)?.toInt()
                        }
                        if (!audioReader.skip(campoAudio)) break
                    }
                }
            }
            if (!reader.skip(element)) break
        }

        val numeroValido = numero ?: return null
        val tipoValido = tipo ?: return null
        return PistaContenedor(
            numero = numeroValido,
            uid = uid,
            tipo = tipoValido,
            codecId = codecId,
            nombre = nombre,
            idioma = idioma,
            idiomaBcp47 = idiomaBcp47,
            esDefault = esDefault,
            esForzada = esForzada,
            esOriginal = esOriginal,
            esComentario = esComentario,
            canales = canales,
            compresionZlib = compresionZlib,
        )
    }

    /**
     * ContentEncodings: ¿los frames de la pista vienen comprimidos
     * con zlib? Solo ese algoritmo se sabe inflar en la Fase 2.
     */
    private fun esCompresionZlib(reader: EbmlReader): Boolean {
        while (reader.hasRemaining()) {
            val encoding = reader.readElementHeader() ?: break
            if (encoding.id == ID_CONTENT_ENCODING) {
                val encodingReader = reader.subReader(encoding)
                var esCompresion = false
                var algoritmo: Long? = null
                while (encodingReader.hasRemaining()) {
                    val campo = encodingReader.readElementHeader() ?: break
                    when (campo.id) {
                        ID_CONTENT_ENCODING_TYPE ->
                            esCompresion = encodingReader.readUint(campo) == 0L
                        ID_CONTENT_COMPRESSION -> {
                            val compressionReader = encodingReader.subReader(campo)
                            while (compressionReader.hasRemaining()) {
                                val campoCompresion =
                                    compressionReader.readElementHeader() ?: break
                                if (campoCompresion.id == ID_CONTENT_COMP_ALGO) {
                                    algoritmo = compressionReader.readUint(campoCompresion)
                                }
                                if (!compressionReader.skip(campoCompresion)) break
                            }
                        }
                    }
                    if (!encodingReader.skip(campo)) break
                }
                if (esCompresion && (algoritmo == null || algoritmo == 0L)) return true
            }
            if (!reader.skip(encoding)) break
        }
        return false
    }

    /** Tags: etiquetas de texto por UID de pista. Señal auxiliar. */
    private fun parseTags(reader: EbmlReader): Map<Long, Map<String, String>> {
        val resultado = mutableMapOf<Long, Map<String, String>>()
        while (reader.hasRemaining()) {
            val element = reader.readElementHeader() ?: break
            if (element.id == ID_TAG) {
                val tagReader = reader.subReader(element)
                var trackUid: Long? = null
                val etiquetas = mutableMapOf<String, String>()
                while (tagReader.hasRemaining()) {
                    val campo = tagReader.readElementHeader() ?: break
                    when (campo.id) {
                        ID_TARGETS -> {
                            val targetsReader = tagReader.subReader(campo)
                            while (targetsReader.hasRemaining()) {
                                val target = targetsReader.readElementHeader() ?: break
                                if (target.id == ID_TARGET_TRACK_UID) {
                                    trackUid = targetsReader.readUint(target)
                                }
                                if (!targetsReader.skip(target)) break
                            }
                        }
                        ID_SIMPLE_TAG -> {
                            val simpleReader = tagReader.subReader(campo)
                            var tagName: String? = null
                            var tagString: String? = null
                            while (simpleReader.hasRemaining()) {
                                val simpleCampo = simpleReader.readElementHeader() ?: break
                                when (simpleCampo.id) {
                                    ID_TAG_NAME -> tagName = simpleReader.readString(simpleCampo)
                                    ID_TAG_STRING -> tagString = simpleReader.readString(simpleCampo)
                                }
                                if (!simpleReader.skip(simpleCampo)) break
                            }
                            if (tagName != null && tagString != null) {
                                etiquetas[tagName] = tagString
                            }
                        }
                    }
                    if (!tagReader.skip(campo)) break
                }
                if (trackUid != null && etiquetas.isNotEmpty()) {
                    resultado[trackUid] = etiquetas
                }
            }
            if (!reader.skip(element)) break
        }
        return resultado
    }

    companion object {
        private const val MIN_BYTES_CABECERA = 8
        private const val MAX_PISTAS = 64

        // IDs Matroska (RFC 9559).
        private const val ID_EBML = 0x1A45DFA3L
        private const val ID_SEGMENT = 0x18538067L
        private const val ID_SEEK_HEAD = 0x114D9B74L
        private const val ID_SEEK = 0x4DBBL
        private const val ID_SEEK_ID = 0x53ABL
        private const val ID_SEEK_POSITION = 0x53ACL
        private const val ID_INFO = 0x1549A966L
        private const val ID_TIMESTAMP_SCALE = 0x2AD7B1L
        private const val ID_DURATION = 0x4489L
        private const val ESCALA_TIMESTAMP_POR_DEFECTO = 1_000_000L
        private const val ID_TRACKS = 0x1654AE6BL
        private const val ID_TAGS = 0x1254C367L
        private const val ID_CLUSTER = 0x1F43B675L

        private const val ID_TRACK_ENTRY = 0xAEL
        private const val ID_TRACK_NUMBER = 0xD7L
        private const val ID_TRACK_UID = 0x73C5L
        private const val ID_TRACK_TYPE = 0x83L
        private const val ID_FLAG_DEFAULT = 0x88L
        private const val ID_FLAG_FORCED = 0x55AAL
        private const val ID_FLAG_ORIGINAL = 0x55AEL
        private const val ID_FLAG_COMMENTARY = 0x55AFL
        private const val ID_NAME = 0x536EL
        private const val ID_LANGUAGE = 0x22B59CL
        private const val ID_LANGUAGE_BCP47 = 0x22B59DL
        private const val ID_CODEC_ID = 0x86L
        private const val ID_AUDIO = 0xE1L
        private const val ID_CHANNELS = 0x9FL

        private const val ID_CONTENT_ENCODINGS = 0x6D80L
        private const val ID_CONTENT_ENCODING = 0x6240L
        private const val ID_CONTENT_ENCODING_TYPE = 0x5033L
        private const val ID_CONTENT_COMPRESSION = 0x5034L
        private const val ID_CONTENT_COMP_ALGO = 0x4254L

        private const val ID_TAG = 0x7373L
        private const val ID_TARGETS = 0x63C0L
        private const val ID_TARGET_TRACK_UID = 0x63C5L
        private const val ID_SIMPLE_TAG = 0x67C8L
        private const val ID_TAG_NAME = 0x45A3L
        private const val ID_TAG_STRING = 0x4487L

        private val ID_TRACKS_BYTES = byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B)
    }
}

/**
 * Lee un elemento completo en [offsetAbsoluto] en dos pasos:
 * primero una ventana pequeña para conocer su tamaño, después
 * exactamente lo que declara. `null` si no es [idEsperado], si
 * declara tamaño desconocido o si supera [maxBytes].
 */
internal suspend fun leerElementoCompleto(
    fuente: FuenteRangos,
    offsetAbsoluto: Long,
    idEsperado: Long,
    maxBytes: Int,
): Pair<EbmlReader, EbmlReader.Element>? {
    val primeraVentana = fuente.leer(offsetAbsoluto, 4 * 1024)
    if (primeraVentana.isEmpty()) return null
    val reader = EbmlReader(primeraVentana, baseOffset = offsetAbsoluto)
    val element = reader.readElementHeader() ?: return null
    if (element.id != idEsperado) return null
    val dataSize = element.dataSize ?: return null
    if (dataSize > maxBytes) return null

    val totalNecesario = element.dataStart + dataSize
    if (totalNecesario <= primeraVentana.size) return reader to element

    val completo = fuente.leer(offsetAbsoluto, totalNecesario.toInt())
    if (completo.size < totalNecesario) return null
    val readerCompleto = EbmlReader(completo, baseOffset = offsetAbsoluto)
    val elementCompleto = readerCompleto.readElementHeader() ?: return null
    if (elementCompleto.id != idEsperado) return null
    return readerCompleto to elementCompleto
}
