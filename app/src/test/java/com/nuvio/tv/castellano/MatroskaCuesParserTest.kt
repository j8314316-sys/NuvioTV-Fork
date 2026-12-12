package com.nuvio.tv.castellano

import com.nuvio.tv.castellano.ebml.ExtractorBloques
import com.nuvio.tv.castellano.ebml.MatroskaCuesParser
import com.nuvio.tv.castellano.ebml.MatroskaProbeParser
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class MatroskaCuesParserTest {

    private val parser = MatroskaProbeParser()

    @Test
    fun `inspeccion detallada expone duracion seek y compresion zlib`() = runTest {
        val inspeccion = parser.inspeccionarDetallado(FuenteMemoria(archivoCompleto()))

        assertNotNull(inspeccion)
        inspeccion!!
        assertEquals(3_600_000L, inspeccion.duracionMs)
        assertEquals(1_000_000L, inspeccion.escalaTimestamp)
        assertTrue(inspeccion.seekEntries.containsKey(MatroskaCuesParser.ID_CUES))

        val subtituloAss = inspeccion.inventario.pistas.first { it.numero == 6 }
        assertEquals("S_TEXT/ASS", subtituloAss.codecId)
        assertTrue(subtituloAss.compresionZlib)
        val forzados = inspeccion.inventario.pistas.first { it.numero == 5 }
        assertFalse(forzados.compresionZlib)
    }

    @Test
    fun `cues devuelve puntos ordenados con tiempo en ms`() = runTest {
        val fuente = FuenteMemoria(archivoCompleto())
        val inspeccion = parser.inspeccionarDetallado(fuente)!!

        val puntos = MatroskaCuesParser().leerCues(fuente, inspeccion)

        assertEquals(listOf(0L, 1_800_000L, 3_600_000L), puntos.map { it.tiempoMs })
        assertTrue(puntos.all { it.posicionCluster > 0 })
    }

    @Test
    fun `cues grande se lee por ventanas de muestreo`() = runTest {
        val fuente = FuenteMemoria(archivoConCuesGrande())
        val inspeccion = parser.inspeccionarDetallado(fuente)!!

        val puntos = MatroskaCuesParser(
            maxBytesCues = 200,
            ventanaBytes = 512,
        ).leerCues(fuente, inspeccion)

        assertTrue(puntos.isNotEmpty())
        assertEquals(puntos.map { it.tiempoMs }.sorted(), puntos.map { it.tiempoMs })
        // Las ventanas caen en torno al 35/50/65 % de 200 puntos.
        assertTrue(puntos.any { it.tiempoMs in 3_600_000L..4_800_000L })
        assertTrue(puntos.any { it.tiempoMs in 5_400_000L..6_600_000L })
    }

    @Test
    fun `extractor saca frames de la pista y salta las demas`() {
        val frames = ExtractorBloques.extraer(clusterDeEjemplo(), numeroPista = 6)

        assertEquals(
            listOf(
                "Hola, vosotros",
                "En un BlockGroup",
                "uno",
                "dos, ¿qué hacéis?",
            ),
            frames.map { String(it.datos, Charsets.UTF_8) },
        )
    }

    @Test
    fun `extractor acepta ventana que empieza en un bloque`() {
        val bloque = simpleBlock(pista = 6, tiempo = 120, texto = "Directo al bloque")

        val frames = ExtractorBloques.extraer(bloque, numeroPista = 6)

        assertEquals(1, frames.size)
        assertEquals(120, frames[0].tiempoRelativo)
        assertEquals("Directo al bloque", String(frames[0].datos, Charsets.UTF_8))
    }

    @Test
    fun `lacing ebml y fijo se decodifican`() {
        // EBML, 3 frames de 5, 3 y 4 bytes: primer tamaño 5, diferencia -2.
        val ebml = bloqueCrudo(
            pista = 6,
            flags = 0x06,
            resto = byteArrayOf(2, 0x85.toByte(), 0xBD.toByte()) +
                "123451234123".toByteArray(),
        )
        assertEquals(
            listOf("12345", "123", "4123"),
            ExtractorBloques.extraer(ebml, 6).map { String(it.datos) },
        )

        // Fijo, 2 frames del mismo tamaño.
        val fijo = bloqueCrudo(
            pista = 6,
            flags = 0x04,
            resto = byteArrayOf(1) + "abcd".toByteArray(),
        )
        assertEquals(
            listOf("ab", "cd"),
            ExtractorBloques.extraer(fijo, 6).map { String(it.datos) },
        )
    }

    // --- Fixtures -------------------------------------------------

    private fun archivoCompleto(): ByteArray {
        val info = FixtureEbml.element(
            0x1549A966, // Info
            FixtureEbml.concat(
                FixtureEbml.uintElement(0x2AD7B1, 1_000_000), // TimestampScale
                FixtureEbml.element(
                    0x4489, // Duration (float64, en unidades de la escala)
                    ByteBuffer.allocate(8).putDouble(3_600_000.0).array(),
                ),
            ),
        )
        val tracks = FixtureEbml.element(
            FixtureEbml.ID_TRACKS,
            FixtureEbml.concat(
                pistaSubtituloAssComprimida(),
                pistaSimple(numero = 1, tipo = 1, uid = 11, codec = "V_MPEG4/ISO/AVC"),
                pistaSimple(
                    numero = 5, tipo = 17, uid = 25, codec = "S_TEXT/UTF8",
                    idioma = "spa", forzada = true,
                ),
            ),
        )
        val cluster = clusterDeEjemplo()

        // Posiciones relativas al Segment; el SeekHead tiene tamaño
        // fijo porque SeekPosition se escribe siempre en 4 bytes.
        val seekHeadProvisional = FixtureEbml.seekHead(
            listOf(0x1549A966L to 0L, FixtureEbml.ID_TRACKS to 0L, MatroskaCuesParser.ID_CUES to 0L),
        )
        val posInfo = seekHeadProvisional.size.toLong()
        val posTracks = posInfo + info.size
        val posCluster = posTracks + tracks.size
        val posCues = posCluster + cluster.size
        val seekHead = FixtureEbml.seekHead(
            listOf(
                0x1549A966L to posInfo,
                FixtureEbml.ID_TRACKS to posTracks,
                MatroskaCuesParser.ID_CUES to posCues,
            ),
        )
        val cues = cuesElement(
            listOf(
                Triple(0L, posCluster, 0L),
                Triple(1_800_000L, posCluster, null),
                Triple(3_600_000L, posCluster, 10L),
            ),
        )
        return FixtureEbml.archivo(seekHead, info, tracks, cluster, cues)
    }

    private fun archivoConCuesGrande(): ByteArray {
        val tracks = FixtureEbml.tracksEstandar()
        val puntos = (0 until 200).map { i ->
            Triple(i * 60_000L, 1_000L + i, null)
        }
        val cues = cuesElement(puntos)
        val seekHeadProvisional = FixtureEbml.seekHead(
            listOf(FixtureEbml.ID_TRACKS to 0L, MatroskaCuesParser.ID_CUES to 0L),
        )
        val posTracks = seekHeadProvisional.size.toLong()
        val posCues = posTracks + tracks.size
        val seekHead = FixtureEbml.seekHead(
            listOf(FixtureEbml.ID_TRACKS to posTracks, MatroskaCuesParser.ID_CUES to posCues),
        )
        return FixtureEbml.archivo(seekHead, tracks, cues)
    }

    private fun cuesElement(puntos: List<Triple<Long, Long, Long?>>): ByteArray =
        FixtureEbml.element(
            MatroskaCuesParser.ID_CUES,
            FixtureEbml.concat(
                *puntos.map { (tiempo, cluster, relativa) ->
                    val posiciones = mutableListOf(
                        FixtureEbml.uintElement(0xF7, 6), // CueTrack
                        FixtureEbml.uintElement(0xF1, cluster, bytes = 4),
                    )
                    relativa?.let { posiciones.add(FixtureEbml.uintElement(0xF0, it)) }
                    FixtureEbml.element(
                        0xBB, // CuePoint
                        FixtureEbml.concat(
                            FixtureEbml.uintElement(0xB3, tiempo, bytes = 4), // CueTime
                            FixtureEbml.element(
                                0xB7, // CueTrackPositions
                                FixtureEbml.concat(*posiciones.toTypedArray()),
                            ),
                        ),
                    )
                }.toTypedArray(),
            ),
        )

    private fun clusterDeEjemplo(): ByteArray = FixtureEbml.element(
        0x1F43B675, // Cluster
        FixtureEbml.concat(
            FixtureEbml.uintElement(0xE7, 1_800_000), // Timestamp
            simpleBlock(pista = 1, tiempo = 0, texto = "bytes de video que se saltan"),
            simpleBlock(pista = 6, tiempo = 40, texto = "Hola, vosotros"),
            FixtureEbml.element(
                0xA0, // BlockGroup
                FixtureEbml.concat(
                    bloqueElemento(0xA1, pista = 6, tiempo = 80, texto = "En un BlockGroup"),
                    FixtureEbml.uintElement(0x9B, 2_000), // BlockDuration
                ),
            ),
            // Lacing Xiph: dos frames con lacing Xiph.
            bloqueCrudo(
                pista = 6,
                flags = 0x02,
                resto = byteArrayOf(1, 3) + "uno".toByteArray() +
                    "dos, ¿qué hacéis?".toByteArray(),
                tiempo = 120,
            ),
        ),
    )

    private fun pistaSimple(
        numero: Int,
        tipo: Int,
        uid: Long,
        codec: String,
        idioma: String? = null,
        forzada: Boolean = false,
    ): ByteArray {
        val campos = mutableListOf(
            FixtureEbml.uintElement(0xD7, numero.toLong()),
            FixtureEbml.uintElement(0x73C5, uid),
            FixtureEbml.uintElement(0x83, tipo.toLong()),
        )
        if (forzada) campos.add(FixtureEbml.uintElement(0x55AA, 1))
        idioma?.let { campos.add(FixtureEbml.stringElement(0x22B59C, it)) }
        campos.add(FixtureEbml.stringElement(0x86, codec))
        return FixtureEbml.element(0xAE, FixtureEbml.concat(*campos.toTypedArray()))
    }

    private fun pistaSubtituloAssComprimida(): ByteArray {
        val contentEncodings = FixtureEbml.element(
            0x6D80, // ContentEncodings
            FixtureEbml.element(
                0x6240, // ContentEncoding
                FixtureEbml.concat(
                    FixtureEbml.uintElement(0x5031, 0), // Order
                    FixtureEbml.uintElement(0x5032, 1), // Scope: frames
                    FixtureEbml.uintElement(0x5033, 0), // Type: compresión
                    FixtureEbml.element(
                        0x5034, // ContentCompression
                        FixtureEbml.uintElement(0x4254, 0), // Algo: zlib
                    ),
                ),
            ),
        )
        return FixtureEbml.element(
            0xAE, // TrackEntry
            FixtureEbml.concat(
                FixtureEbml.uintElement(0xD7, 6),
                FixtureEbml.uintElement(0x73C5, 26),
                FixtureEbml.uintElement(0x83, 17),
                FixtureEbml.stringElement(0x22B59C, "spa"),
                FixtureEbml.stringElement(0x86, "S_TEXT/ASS"),
                contentEncodings,
            ),
        )
    }

    private fun simpleBlock(pista: Int, tiempo: Int, texto: String): ByteArray =
        bloqueElemento(0xA3, pista, tiempo, texto)

    private fun bloqueElemento(
        id: Long,
        pista: Int,
        tiempo: Int,
        texto: String,
    ): ByteArray = FixtureEbml.element(
        id,
        cabeceraBloque(pista, tiempo, flags = 0) + texto.toByteArray(Charsets.UTF_8),
    )

    private fun bloqueCrudo(
        pista: Int,
        flags: Int,
        resto: ByteArray,
        tiempo: Int = 0,
    ): ByteArray = FixtureEbml.element(
        0xA3,
        cabeceraBloque(pista, tiempo, flags) + resto,
    )

    private fun cabeceraBloque(pista: Int, tiempo: Int, flags: Int): ByteArray =
        byteArrayOf(
            (0x80 or pista).toByte(),
            (tiempo shr 8).toByte(),
            tiempo.toByte(),
            flags.toByte(),
        )
}
