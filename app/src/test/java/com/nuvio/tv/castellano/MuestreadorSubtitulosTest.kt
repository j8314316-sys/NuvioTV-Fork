package com.nuvio.tv.castellano

import com.nuvio.tv.castellano.ebml.MatroskaCuesParser
import com.nuvio.tv.castellano.ebml.MatroskaProbeParser
import com.nuvio.tv.castellano.ebml.ResultadoInspeccion
import com.nuvio.tv.castellano.subtitulos.MuestreadorSubtitulos
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.zip.Deflater

class MuestreadorSubtitulosTest {

    private val parser = MatroskaProbeParser()
    private val muestreador = MuestreadorSubtitulos()

    @Test
    fun `muestrea dialogo central y creditos dentro de presupuesto`() = runTest {
        val fuente = FuenteMemoria(archivoConSubtitulos())
        val inspeccion = parser.inspeccionarDetallado(fuente)!!

        val muestra = muestreador.muestrear(fuente, inspeccion)

        assertNotNull(muestra)
        muestra!!
        assertEquals(6, muestra.numeroPista)
        assertEquals(45, muestra.lineasDialogo.size)
        assertTrue(muestra.esSuficiente)
        assertTrue(muestra.lineasDialogo.all { it.contains("vosotros") })
        assertEquals(listOf("Doblaje realizado en Tecnison, Madrid"), muestra.lineasCreditos)
        assertTrue(muestra.peticiones <= MuestreadorSubtitulos.MAX_PETICIONES)
        assertTrue(muestra.bytesLeidos <= MuestreadorSubtitulos.MAX_BYTES)
    }

    @Test
    fun `decodifica ass comprimido con zlib y limpia etiquetas`() = runTest {
        val fuente = FuenteMemoria(archivoAssComprimido())
        val inspeccion = parser.inspeccionarDetallado(fuente)!!

        val muestra = muestreador.muestrear(fuente, inspeccion)

        assertNotNull(muestra)
        assertEquals(
            listOf("Hola, vosotros", "¿qué hacéis aquí?"),
            muestra!!.lineasDialogo,
        )
        assertFalse(muestra.esSuficiente)
    }

    @Test
    fun `sin pista de texto en espanol no hay muestra`() = runTest {
        val inspeccion = ResultadoInspeccion(
            inventario = InventarioContenedor(
                pistas = listOf(
                    pistaSubtitulos(numero = 5, codec = "S_TEXT/UTF8", forzada = true),
                    pistaSubtitulos(numero = 6, codec = "S_HDMV/PGS"),
                    pistaSubtitulos(numero = 7, codec = "S_TEXT/UTF8", idioma = "eng"),
                ),
            ),
            seekEntries = mapOf(MatroskaCuesParser.ID_CUES to 0L),
            segmentDataStart = 0L,
            duracionMs = 3_600_000L,
            escalaTimestamp = 1_000_000L,
        )

        assertNull(muestreador.muestrear(FuenteMemoria(ByteArray(0)), inspeccion))
    }

    @Test
    fun `el presupuesto corta las lecturas`() = runTest {
        val fuente = FuenteMemoria(archivoConSubtitulos())
        val inspeccion = parser.inspeccionarDetallado(fuente)!!

        // Dos peticiones: cabecera de Cues y Cues completo. No queda
        // para ningún Cluster.
        val muestra = MuestreadorSubtitulos(maxPeticiones = 2)
            .muestrear(fuente, inspeccion)

        assertNotNull(muestra)
        assertEquals(2, muestra!!.peticiones)
        assertTrue(muestra.lineasDialogo.isEmpty())
    }

    // --- Fixtures -------------------------------------------------

    private fun archivoConSubtitulos(): ByteArray {
        val clusters = listOf(
            clusterConLineas(punto = "35", lineas = 15),
            clusterConLineas(punto = "50", lineas = 15),
            clusterConLineas(punto = "65", lineas = 15),
            clusterConLineas(
                punto = "creditos",
                textos = listOf("Doblaje realizado en Tecnison, Madrid"),
            ),
        )
        return archivoConClusters(
            tracks = tracksConSubtitulo(codec = "S_TEXT/UTF8", comprimida = false),
            clusters = clusters,
            tiemposCue = listOf(1_260_000L, 1_800_000L, 2_340_000L, 3_528_000L),
        )
    }

    private fun archivoAssComprimido(): ByteArray {
        val payloadAss = "0,0,Default,,0,0,0,,{\\an8}Hola, vosotros\\N¿qué hacéis aquí?"
        val cluster = FixtureEbml.element(
            0x1F43B675,
            FixtureEbml.concat(
                FixtureEbml.uintElement(0xE7, 1_800_000),
                bloque(pista = 6, datos = comprimir(payloadAss.toByteArray(Charsets.UTF_8))),
            ),
        )
        return archivoConClusters(
            tracks = tracksConSubtitulo(codec = "S_TEXT/ASS", comprimida = true),
            clusters = listOf(cluster),
            tiemposCue = listOf(1_800_000L),
        )
    }

    private fun archivoConClusters(
        tracks: ByteArray,
        clusters: List<ByteArray>,
        tiemposCue: List<Long>,
    ): ByteArray {
        val info = FixtureEbml.element(
            0x1549A966,
            FixtureEbml.concat(
                FixtureEbml.uintElement(0x2AD7B1, 1_000_000),
                FixtureEbml.element(
                    0x4489,
                    ByteBuffer.allocate(8).putDouble(3_600_000.0).array(),
                ),
            ),
        )
        val seekHeadProvisional = FixtureEbml.seekHead(
            listOf(
                0x1549A966L to 0L,
                FixtureEbml.ID_TRACKS to 0L,
                MatroskaCuesParser.ID_CUES to 0L,
            ),
        )
        var posicion = seekHeadProvisional.size.toLong()
        val posInfo = posicion; posicion += info.size
        val posTracks = posicion; posicion += tracks.size
        val posicionesCluster = clusters.map { cluster ->
            val pos = posicion
            posicion += cluster.size
            pos
        }
        val posCues = posicion
        val seekHead = FixtureEbml.seekHead(
            listOf(
                0x1549A966L to posInfo,
                FixtureEbml.ID_TRACKS to posTracks,
                MatroskaCuesParser.ID_CUES to posCues,
            ),
        )
        val cues = FixtureEbml.element(
            MatroskaCuesParser.ID_CUES,
            FixtureEbml.concat(
                *tiemposCue.zip(posicionesCluster).map { (tiempo, cluster) ->
                    FixtureEbml.element(
                        0xBB,
                        FixtureEbml.concat(
                            FixtureEbml.uintElement(0xB3, tiempo, bytes = 4),
                            FixtureEbml.element(
                                0xB7,
                                FixtureEbml.concat(
                                    FixtureEbml.uintElement(0xF7, 6),
                                    FixtureEbml.uintElement(0xF1, cluster, bytes = 4),
                                ),
                            ),
                        ),
                    )
                }.toTypedArray(),
            ),
        )
        return FixtureEbml.archivo(
            seekHead, info, tracks, *clusters.toTypedArray(), cues,
        )
    }

    private fun tracksConSubtitulo(codec: String, comprimida: Boolean): ByteArray {
        val campos = mutableListOf(
            FixtureEbml.uintElement(0xD7, 6),
            FixtureEbml.uintElement(0x73C5, 26),
            FixtureEbml.uintElement(0x83, 17),
            FixtureEbml.uintElement(0x88, 1), // FlagDefault
            FixtureEbml.stringElement(0x22B59C, "spa"),
            FixtureEbml.stringElement(0x86, codec),
        )
        if (comprimida) {
            campos.add(
                FixtureEbml.element(
                    0x6D80,
                    FixtureEbml.element(
                        0x6240,
                        FixtureEbml.concat(
                            FixtureEbml.uintElement(0x5033, 0),
                            FixtureEbml.element(
                                0x5034,
                                FixtureEbml.uintElement(0x4254, 0),
                            ),
                        ),
                    ),
                ),
            )
        }
        return FixtureEbml.element(
            FixtureEbml.ID_TRACKS,
            FixtureEbml.concat(
                FixtureEbml.element(0xAE, FixtureEbml.concat(*campos.toTypedArray())),
            ),
        )
    }

    private fun clusterConLineas(
        punto: String,
        lineas: Int = 0,
        textos: List<String>? = null,
    ): ByteArray {
        val lineasTexto = textos ?: (1..lineas).map {
            "Línea $it del punto $punto: vosotros siempre hacéis lo mismo"
        }
        return FixtureEbml.element(
            0x1F43B675,
            FixtureEbml.concat(
                FixtureEbml.uintElement(0xE7, 0),
                *lineasTexto.map { bloque(pista = 6, datos = it.toByteArray(Charsets.UTF_8)) }
                    .toTypedArray(),
            ),
        )
    }

    private fun bloque(pista: Int, datos: ByteArray): ByteArray = FixtureEbml.element(
        0xA3, // SimpleBlock
        byteArrayOf((0x80 or pista).toByte(), 0, 0, 0) + datos,
    )

    private fun comprimir(datos: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(datos)
        deflater.finish()
        val salida = ByteArray(datos.size + 64)
        val escritos = deflater.deflate(salida)
        deflater.end()
        return salida.copyOf(escritos)
    }

    private fun pistaSubtitulos(
        numero: Int,
        codec: String,
        idioma: String = "spa",
        forzada: Boolean = false,
    ) = PistaContenedor(
        numero = numero,
        uid = numero.toLong(),
        tipo = TipoPista.SUBTITULOS,
        codecId = codec,
        nombre = null,
        idioma = idioma,
        idiomaBcp47 = null,
        esDefault = false,
        esForzada = forzada,
        esOriginal = false,
        esComentario = false,
        canales = null,
    )
}
