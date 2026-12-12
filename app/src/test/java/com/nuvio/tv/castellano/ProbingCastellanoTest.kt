package com.nuvio.tv.castellano

import com.nuvio.tv.domain.model.ProxyHeaders
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProbingCastellanoTest {

    private lateinit var server: MockWebServer
    private lateinit var probing: ProbingCastellano

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
        probing = ProbingCastellano(OkHttpClient())
    }

    @After
    fun stop() {
        server.shutdown()
    }

    @Test
    fun `probing con Range devuelve el veredicto del contenedor`() = runBlocking {
        val archivo = FixtureEbml.archivo(FixtureEbml.tracksEstandar())
        server.dispatcher = dispatcherRange(archivo)

        val resultado = probing.probar(stream(server.url("/pelicula.mkv").toString()))

        // tracksEstandar trae es-ES y es-419: dual con castellano.
        assertEquals(VeredictoContenedor.DUAL_CON_CASTELLANO, resultado.veredicto)
        assertTrue(resultado.peticiones in 1..4)
        assertTrue(resultado.bytesDescargados <= archivo.size)
    }

    @Test
    fun `servidor que ignora Range se aprovecha desde el principio`() = runBlocking {
        val archivo = FixtureEbml.archivo(FixtureEbml.tracksEstandar())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(archivo))
        }

        val resultado = probing.probar(stream(server.url("/pelicula.mkv").toString()))

        assertEquals(VeredictoContenedor.DUAL_CON_CASTELLANO, resultado.veredicto)
        assertEquals(1, resultado.peticiones)
    }

    @Test
    fun `un 404 es no concluyente sin lanzar`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(404)
        }

        val resultado = probing.probar(stream(server.url("/pelicula.mkv").toString()))

        assertEquals(VeredictoContenedor.NO_CONCLUYENTE, resultado.veredicto)
    }

    @Test
    fun `un mp4 no es probable y no genera peticiones`() = runBlocking {
        val resultado = probing.probar(
            stream(server.url("/pelicula.mp4").toString(), filename = "pelicula.mp4"),
        )

        assertEquals(VeredictoContenedor.NO_CONCLUYENTE, resultado.veredicto)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `el presupuesto de bytes se respeta`() = runBlocking {
        val archivo = FixtureEbml.archivo(FixtureEbml.tracksEstandar())
        server.dispatcher = dispatcherRange(archivo)
        val probingConPocoPresupuesto = ProbingCastellano(
            okHttpClient = OkHttpClient(),
            timeoutMs = 4_000,
            maxPeticiones = 4,
            maxBytes = 100,
        )

        val resultado = probingConPocoPresupuesto.probar(
            stream(server.url("/pelicula.mkv").toString()),
        )

        assertEquals(VeredictoContenedor.NO_CONCLUYENTE, resultado.veredicto)
        assertTrue(resultado.bytesDescargados <= 100)
    }

    @Test
    fun `se envian Range y los proxyHeaders del stream`() = runBlocking {
        val archivo = FixtureEbml.archivo(FixtureEbml.tracksEstandar())
        server.dispatcher = dispatcherRange(archivo)

        probing.probar(
            stream(
                url = server.url("/pelicula.mkv").toString(),
                headers = mapOf("X-Custom" to "valor"),
            ),
        )

        val peticion = server.takeRequest()
        assertTrue(peticion.getHeader("Range")?.startsWith("bytes=0-") == true)
        assertEquals("valor", peticion.getHeader("X-Custom"))
    }

    @Test
    fun `probarCandidatos se detiene al confirmar castellano`() = runBlocking {
        val archivo = FixtureEbml.archivo(FixtureEbml.tracksEstandar())
        server.dispatcher = dispatcherRange(archivo)
        val candidatos = (1..4).map { i ->
            stream(server.url("/pelicula$i.mkv").toString())
        }

        val resultados = probing.probarCandidatos(candidatos)

        assertEquals(1, resultados.size)
        assertEquals(
            VeredictoContenedor.DUAL_CON_CASTELLANO,
            resultados.values.first().veredicto,
        )
    }

    @Test
    fun `ambiguo con subtitulos peninsulares pasa a probable castellano`() = runBlocking {
        val archivo = archivoAmbiguoConSubtitulos()
        server.dispatcher = dispatcherRange(archivo)

        val resultado = probing.probar(stream(server.url("/pelicula.mkv").toString()))

        assertEquals(
            VeredictoContenedor.CASTELLANO_PROBABLE_SUBTITULOS,
            resultado.veredicto,
        )
        assertNotNull(resultado.resultadoProxy)
        assertTrue(resultado.proxyCompletado)
        assertTrue(resultado.peticiones <= 4 + 6)
        assertTrue(resultado.bytesDescargados <= 512 * 1024 + 768 * 1024)
    }

    /**
     * Audio `spa` sin dialecto (ambiguo) + subtítulos de texto en
     * español con diálogo peninsular muestreable vía Cues.
     */
    private fun archivoAmbiguoConSubtitulos(): ByteArray {
        fun pista(numero: Int, tipo: Int, codec: String): ByteArray =
            FixtureEbml.element(
                0xAE,
                FixtureEbml.concat(
                    FixtureEbml.uintElement(0xD7, numero.toLong()),
                    FixtureEbml.uintElement(0x73C5, (numero * 10).toLong()),
                    FixtureEbml.uintElement(0x83, tipo.toLong()),
                    FixtureEbml.stringElement(0x22B59C, "spa"),
                    FixtureEbml.stringElement(0x86, codec),
                ),
            )
        val tracks = FixtureEbml.element(
            FixtureEbml.ID_TRACKS,
            FixtureEbml.concat(
                pista(numero = 2, tipo = 2, codec = "A_EAC3"),
                pista(numero = 6, tipo = 17, codec = "S_TEXT/UTF8"),
            ),
        )
        val info = FixtureEbml.element(
            0x1549A966,
            FixtureEbml.concat(
                FixtureEbml.uintElement(0x2AD7B1, 1_000_000),
                FixtureEbml.element(
                    0x4489,
                    java.nio.ByteBuffer.allocate(8).putDouble(3_600_000.0).array(),
                ),
            ),
        )
        val lineas = (1..45).map {
            "Línea $it: vosotros siempre hacéis lo mismo, ¿vale?"
        }
        val cluster = FixtureEbml.element(
            0x1F43B675,
            FixtureEbml.concat(
                FixtureEbml.uintElement(0xE7, 1_800_000),
                *lineas.map { linea ->
                    FixtureEbml.element(
                        0xA3,
                        byteArrayOf(0x86.toByte(), 0, 0, 0) +
                            linea.toByteArray(Charsets.UTF_8),
                    )
                }.toTypedArray(),
            ),
        )
        val idCues = 0x1C53BB6BL
        val seekHeadProvisional = FixtureEbml.seekHead(
            listOf(0x1549A966L to 0L, FixtureEbml.ID_TRACKS to 0L, idCues to 0L),
        )
        var posicion = seekHeadProvisional.size.toLong()
        val posInfo = posicion; posicion += info.size
        val posTracks = posicion; posicion += tracks.size
        val posCluster = posicion; posicion += cluster.size
        val posCues = posicion
        val seekHead = FixtureEbml.seekHead(
            listOf(
                0x1549A966L to posInfo,
                FixtureEbml.ID_TRACKS to posTracks,
                idCues to posCues,
            ),
        )
        val cues = FixtureEbml.element(
            idCues,
            FixtureEbml.element(
                0xBB,
                FixtureEbml.concat(
                    FixtureEbml.uintElement(0xB3, 1_800_000, bytes = 4),
                    FixtureEbml.element(
                        0xB7,
                        FixtureEbml.concat(
                            FixtureEbml.uintElement(0xF7, 6),
                            FixtureEbml.uintElement(0xF1, posCluster, bytes = 4),
                        ),
                    ),
                ),
            ),
        )
        return FixtureEbml.archivo(seekHead, info, tracks, cluster, cues)
    }

    /** Servidor que honra Range como un debrid de verdad. */
    private fun dispatcherRange(archivo: ByteArray): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val range = request.getHeader("Range") ?: return MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(archivo))
            val partes = range.removePrefix("bytes=").split("-")
            val inicio = partes[0].toInt()
            val fin = minOf(partes[1].toInt(), archivo.size - 1)
            if (inicio > fin) {
                return MockResponse()
                    .setResponseCode(416)
                    .setHeader("Content-Range", "bytes */${archivo.size}")
            }
            return MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes $inicio-$fin/${archivo.size}")
                .setBody(Buffer().write(archivo.copyOfRange(inicio, fin + 1)))
        }
    }

    private fun stream(
        url: String,
        filename: String? = "pelicula.mkv",
        headers: Map<String, String> = emptyMap(),
    ): Stream = Stream(
        name = "Fuente de prueba",
        title = null,
        description = null,
        url = url,
        ytId = null,
        infoHash = null,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = StreamBehaviorHints(
            notWebReady = null,
            bingeGroup = null,
            countryWhitelist = null,
            proxyHeaders = ProxyHeaders(request = headers, response = null),
            filename = filename,
        ),
        addonName = "AddonPrueba",
        addonLogo = null,
    )
}
