package com.nuvio.tv.castellano

import com.nuvio.tv.castellano.ebml.EbmlReader
import com.nuvio.tv.castellano.ebml.FuenteRangos
import com.nuvio.tv.castellano.ebml.MatroskaProbeParser
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatroskaProbeParserTest {

    private val parser = MatroskaProbeParser(
        ventanaInicialBytes = 4096,
        ventanaFinalBytes = 8192,
    )

    @Test
    fun `tracks en cabecera con BCP47, comentario y tags`() = runBlocking {
        val archivo = FixtureEbml.archivo(
            FixtureEbml.tracksEstandar(),
            FixtureEbml.tagsDeEjemplo(),
            segmentTamanoDesconocido = false,
        )

        val inventario = parser.inspeccionar(FuenteMemoria(archivo))

        assertTrue(inventario != null)
        val inv = inventario!!
        assertEquals(5, inv.pistas.size)
        // El comentario en español no cuenta como audio principal.
        assertEquals(listOf(2, 3), inv.pistasAudioPrincipal.map { it.numero })

        val castellano = inv.pistas.first { it.numero == 2 }
        assertEquals("spa", castellano.idioma)
        assertEquals("es-ES", castellano.idiomaBcp47)
        // RFC 9559: BCP47 manda sobre Language.
        assertEquals("es-ES", castellano.idiomaEfectivo)
        assertEquals("A_EAC3", castellano.codecId)
        assertEquals(6, castellano.canales)
        assertFalse(castellano.esComentario)

        val latino = inv.pistas.first { it.numero == 3 }
        assertEquals("es-419", latino.idiomaEfectivo)

        val comentario = inv.pistas.first { it.numero == 4 }
        assertTrue(comentario.esComentario)

        assertEquals("BluRay ES", inv.etiquetasPorPistaUid[22L]?.get("SOURCE"))
    }

    @Test
    fun `tracks al final localizados por SeekHead`() = runBlocking {
        val tracks = FixtureEbml.tracksEstandar()
        val tags = FixtureEbml.tagsDeEjemplo()
        val cluster = FixtureEbml.cluster(tamanoPayload = 20_000)

        // SeekPosition con uint de 4 bytes fijos: el SeekHead ocupa lo
        // mismo con posiciones de relleno que con las reales.
        val seekHeadRelleno = FixtureEbml.seekHead(
            listOf(FixtureEbml.ID_TRACKS to 0L, FixtureEbml.ID_TAGS to 0L),
        )
        val tracksPos = (seekHeadRelleno.size + cluster.size).toLong()
        val tagsPos = tracksPos + tracks.size
        val seekHead = FixtureEbml.seekHead(
            listOf(FixtureEbml.ID_TRACKS to tracksPos, FixtureEbml.ID_TAGS to tagsPos),
        )
        assertEquals(seekHeadRelleno.size, seekHead.size)

        val archivo = FixtureEbml.archivo(seekHead, cluster, tracks, tags)
        val fuente = FuenteMemoria(archivo)

        val inventario = parser.inspeccionar(fuente)

        assertTrue(inventario != null)
        assertEquals(5, inventario!!.pistas.size)
        assertEquals("BluRay ES", inventario!!.etiquetasPorPistaUid[22L]?.get("SOURCE"))
        // Nunca se lee el payload del Cluster: ninguna lectura cae
        // entera dentro de él salvo la ventana inicial de cabecera.
        val lecturasGrandes = fuente.lecturas.filter { it.second > 4096 }
        assertTrue(lecturasGrandes.isEmpty())
    }

    @Test
    fun `sin SeekHead se busca Tracks en la ventana final`() = runBlocking {
        val archivo = FixtureEbml.archivo(
            FixtureEbml.cluster(tamanoPayload = 20_000),
            FixtureEbml.tracksEstandar(),
        )

        val inventario = parser.inspeccionar(FuenteMemoria(archivo))

        assertTrue(inventario != null)
        assertEquals(listOf(2, 3), inventario!!.pistasAudioPrincipal.map { it.numero })
    }

    @Test
    fun `un archivo que no es Matroska devuelve null`() = runBlocking {
        val noMatroska = "esto no es un contenedor ebml".toByteArray(Charsets.UTF_8)
        assertNull(parser.inspeccionar(FuenteMemoria(noMatroska)))
    }

    @Test
    fun `cabecera truncada devuelve null sin lanzar`() = runBlocking {
        val tracks = FixtureEbml.tracksEstandar()
        val truncado = FixtureEbml.archivo(tracks).copyOf(20)
        assertNull(parser.inspeccionar(FuenteMemoria(truncado)))
    }

    @Test
    fun `vint invalido devuelve null sin lanzar`() = runBlocking {
        assertNull(parser.inspeccionar(FuenteMemoria(ByteArray(64))))
    }
}

class EbmlReaderTest {

    @Test
    fun `tamano desconocido se lee como null`() {
        val bytes = FixtureEbml.concat(
            FixtureEbml.idBytes(0x18538067),
            FixtureEbml.tamanoDesconocido(),
            byteArrayOf(1, 2, 3),
        )
        val reader = EbmlReader(bytes)
        val element = reader.readElementHeader()
        assertTrue(element != null)
        assertEquals(0x18538067L, element!!.id)
        assertNull(element.dataSize)
        assertTrue(element.hasUnknownSize)
    }

    @Test
    fun `uint y string se leen de su elemento`() {
        val bytes = FixtureEbml.concat(
            FixtureEbml.uintElement(0xD7, 7),
            FixtureEbml.stringElement(0x536E, "Castellano"),
        )
        val reader = EbmlReader(bytes)

        val numero = reader.readElementHeader()!!
        assertEquals(7L, reader.readUint(numero))
        assertTrue(reader.skip(numero))

        val nombre = reader.readElementHeader()!!
        assertEquals("Castellano", reader.readString(nombre))
    }
}

/** Fuente en memoria que registra las lecturas para poder auditarlas. */
internal class FuenteMemoria(private val bytes: ByteArray) : FuenteRangos {
    val lecturas = mutableListOf<Pair<Long, Int>>()

    override val tamanoTotal: Long = bytes.size.toLong()

    override suspend fun leer(inicio: Long, longitud: Int): ByteArray {
        lecturas.add(inicio to longitud)
        if (inicio >= bytes.size) return ByteArray(0)
        val desde = inicio.toInt()
        val hasta = minOf(bytes.size, desde + longitud)
        return bytes.copyOfRange(desde, hasta)
    }
}

/**
 * Constructor de fixtures EBML en código: ningún binario en el repo.
 * Solo codifica lo que el parser lee, con la misma semántica que un
 * muxer real (IDs con bit marcador, tamaños vint, SeekPosition
 * relativa al inicio de datos del Segment).
 */
internal object FixtureEbml {

    const val ID_TRACKS = 0x1654AE6BL
    const val ID_TAGS = 0x1254C367L

    fun archivo(
        vararg elementosSegment: ByteArray,
        segmentTamanoDesconocido: Boolean = true,
    ): ByteArray {
        val contenidoSegment = concat(*elementosSegment)
        val segment = concat(
            idBytes(0x18538067),
            if (segmentTamanoDesconocido) {
                tamanoDesconocido()
            } else {
                sizeBytes(contenidoSegment.size)
            },
            contenidoSegment,
        )
        return concat(cabeceraEbml(), segment)
    }

    fun tracksEstandar(): ByteArray = element(
        ID_TRACKS,
        concat(
            trackEntry(numero = 1, tipo = 1, uid = 11, codec = "V_MPEG4/ISO/AVC"),
            trackEntry(
                numero = 2, tipo = 2, uid = 22, codec = "A_EAC3",
                nombre = "Castellano", idioma = "spa", idiomaBcp47 = "es-ES",
                canales = 6,
            ),
            trackEntry(
                numero = 3, tipo = 2, uid = 23, codec = "A_AC3",
                nombre = "Latino", idioma = "spa", idiomaBcp47 = "es-419",
                canales = 6,
            ),
            trackEntry(
                numero = 4, tipo = 2, uid = 24, codec = "A_AAC",
                nombre = "Comentarios del director", idioma = "spa",
                canales = 2, comentario = true,
            ),
            trackEntry(
                numero = 5, tipo = 17, uid = 25, codec = "S_TEXT/UTF8",
                nombre = "Forzados", idioma = "spa", forzada = true,
            ),
        ),
    )

    fun tagsDeEjemplo(): ByteArray = element(
        ID_TAGS,
        element(
            0x7373, // Tag
            concat(
                element(0x63C0, uintElement(0x63C5, 22)), // Targets > TrackUID
                element(
                    0x67C8, // SimpleTag
                    concat(
                        stringElement(0x45A3, "SOURCE"),
                        stringElement(0x4487, "BluRay ES"),
                    ),
                ),
            ),
        ),
    )

    fun seekHead(entries: List<Pair<Long, Long>>): ByteArray = element(
        0x114D9B74,
        concat(
            *entries.map { (seekId, seekPosition) ->
                element(
                    0x4DBB, // Seek
                    concat(
                        element(0x53AB, idBytes(seekId)), // SeekID
                        uintElement(0x53AC, seekPosition, bytes = 4), // SeekPosition
                    ),
                )
            }.toTypedArray(),
        ),
    )

    fun cluster(tamanoPayload: Int): ByteArray =
        element(0x1F43B675, ByteArray(tamanoPayload) { 0x55 })

    private fun cabeceraEbml(): ByteArray = element(
        0x1A45DFA3,
        concat(
            uintElement(0x4286, 1), // EBMLVersion
            stringElement(0x4282, "matroska"), // DocType
        ),
    )

    private fun trackEntry(
        numero: Int,
        tipo: Int,
        uid: Long,
        codec: String,
        nombre: String? = null,
        idioma: String? = null,
        idiomaBcp47: String? = null,
        canales: Int? = null,
        comentario: Boolean = false,
        forzada: Boolean = false,
    ): ByteArray {
        val campos = mutableListOf<ByteArray>()
        campos.add(uintElement(0xD7, numero.toLong())) // TrackNumber
        campos.add(uintElement(0x73C5, uid)) // TrackUID
        campos.add(uintElement(0x83, tipo.toLong())) // TrackType
        if (forzada) campos.add(uintElement(0x55AA, 1)) // FlagForced
        if (comentario) campos.add(uintElement(0x55AF, 1)) // FlagCommentary
        nombre?.let { campos.add(stringElement(0x536E, it)) }
        idioma?.let { campos.add(stringElement(0x22B59C, it)) }
        idiomaBcp47?.let { campos.add(stringElement(0x22B59D, it)) }
        campos.add(stringElement(0x86, codec)) // CodecID
        canales?.let {
            campos.add(element(0xE1, uintElement(0x9F, it.toLong()))) // Audio > Channels
        }
        return element(0xAE, concat(*campos.toTypedArray()))
    }

    fun element(id: Long, payload: ByteArray): ByteArray =
        concat(idBytes(id), sizeBytes(payload.size), payload)

    fun uintElement(id: Long, value: Long, bytes: Int = 0): ByteArray {
        val longitud = if (bytes > 0) {
            bytes
        } else {
            var n = 1
            while (value >= (1L shl (8 * n))) n++
            n
        }
        val payload = ByteArray(longitud) { i ->
            (value shr (8 * (longitud - 1 - i))).toByte()
        }
        return element(id, payload)
    }

    fun stringElement(id: Long, value: String): ByteArray =
        element(id, value.toByteArray(Charsets.UTF_8))

    fun idBytes(id: Long): ByteArray {
        val longitud = when {
            id <= 0xFF -> 1
            id <= 0xFFFF -> 2
            id <= 0xFFFFFF -> 3
            else -> 4
        }
        return ByteArray(longitud) { i ->
            (id shr (8 * (longitud - 1 - i))).toByte()
        }
    }

    fun sizeBytes(size: Int): ByteArray {
        var longitud = 1
        while (size >= (1 shl (7 * longitud)) - 1) longitud++
        val codificado = size or (1 shl (7 * longitud))
        return ByteArray(longitud) { i ->
            (codificado shr (8 * (longitud - 1 - i))).toByte()
        }
    }

    fun tamanoDesconocido(): ByteArray =
        ByteArray(8) { i -> if (i == 0) 0x01 else 0xFF.toByte() }

    fun concat(vararg arrays: ByteArray): ByteArray {
        val salida = ByteArrayOutputStream()
        for (array in arrays) salida.write(array)
        return salida.toByteArray()
    }
}
