package com.nuvio.tv.castellano

import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CacheVeredictosTest {

    @get:Rule
    val carpeta = TemporaryFolder()

    private fun cache(maxEntradas: Int = 100): Pair<CacheVeredictos, File> {
        val archivo = File(carpeta.root, "veredictos.json")
        return CacheVeredictos(archivo, maxEntradas) to archivo
    }

    private fun resultadoDual(): ResultadoProbing = ResultadoProbing(
        veredicto = VeredictoContenedor.DUAL_CON_CASTELLANO,
        inventario = InventarioContenedor(
            pistas = listOf(
                PistaContenedor(
                    numero = 2, uid = 22, tipo = TipoPista.AUDIO,
                    codecId = "A_EAC3", nombre = "Castellano",
                    idioma = "spa", idiomaBcp47 = "es-ES",
                    esDefault = true, esForzada = false,
                    esOriginal = false, esComentario = false, canales = 6,
                ),
            ),
            etiquetasPorPistaUid = mapOf(22L to mapOf("SOURCE" to "BluRay ES")),
        ),
        peticiones = 1,
        bytesDescargados = 1024,
    )

    @Test
    fun `guardar y obtener por infoHash sobrevive a otra instancia`() = runBlocking {
        val (cache, archivo) = cache()
        val stream = stream(infoHash = "ABC123", fileIdx = 1, videoSize = 1_000_000)

        cache.guardar(stream, resultadoDual())
        val recuperado = CacheVeredictos(archivo, 100).obtener(stream)

        assertNotNull(recuperado)
        assertEquals(VeredictoContenedor.DUAL_CON_CASTELLANO, recuperado!!.veredicto)
        assertEquals("es-ES", recuperado.inventario.pistas.first().idiomaEfectivo)
        assertEquals(
            "BluRay ES",
            recuperado.inventario.etiquetasPorPistaUid[22L]?.get("SOURCE"),
        )
    }

    @Test
    fun `la URL no forma parte de la identidad`() = runBlocking {
        val (cache, _) = cache()
        cache.guardar(
            stream(infoHash = "abc123", fileIdx = 1, url = "https://debrid.example/uno"),
            resultadoDual(),
        )

        val recuperado = cache.obtener(
            stream(infoHash = "ABC123", fileIdx = 1, url = "https://otro.example/dos"),
        )

        assertNotNull(recuperado)
    }

    @Test
    fun `un no concluyente no se cachea`() = runBlocking {
        val (cache, _) = cache()
        val stream = stream(infoHash = "abc123", fileIdx = 0)

        cache.guardar(stream, ResultadoProbing.NO_CONCLUYENTE)

        assertNull(cache.obtener(stream))
    }

    @Test
    fun `sin identidad estable no se cachea`() = runBlocking {
        val (cache, _) = cache()
        val stream = stream(infoHash = null, fileIdx = null)

        cache.guardar(stream, resultadoDual())

        assertNull(cache.obtener(stream))
        assertNull(IdentidadArchivo.clavePara(stream))
    }

    @Test
    fun `mismo infoHash con otro tamano no devuelve el veredicto`() = runBlocking {
        val (cache, _) = cache()
        cache.guardar(
            stream(infoHash = "abc123", fileIdx = 1, videoSize = 1_000_000),
            resultadoDual(),
        )

        val recuperado = cache.obtener(
            stream(infoHash = "abc123", fileIdx = 1, videoSize = 2_000_000),
        )

        assertNull(recuperado)
    }

    @Test
    fun `moviehash con tamano sirve de identidad sin infoHash`() = runBlocking {
        val (cache, _) = cache()
        val stream = stream(
            infoHash = null, fileIdx = null,
            videoHash = "0123456789abcdef", videoSize = 1_000_000,
        )

        cache.guardar(stream, resultadoDual())

        assertNotNull(cache.obtener(stream))
        assertEquals(
            "mh:0123456789abcdef:1000000",
            IdentidadArchivo.clavePara(stream),
        )
    }

    @Test
    fun `la expulsion LRU respeta el tope de entradas`() = runBlocking {
        val (cache, _) = cache(maxEntradas = 2)
        val uno = stream(infoHash = "hash1", fileIdx = 0)
        val dos = stream(infoHash = "hash2", fileIdx = 0)
        val tres = stream(infoHash = "hash3", fileIdx = 0)

        cache.guardar(uno, resultadoDual())
        Thread.sleep(2)
        cache.guardar(dos, resultadoDual())
        Thread.sleep(2)
        // Tocar "uno" lo convierte en el más reciente.
        assertNotNull(cache.obtener(uno))
        Thread.sleep(2)
        cache.guardar(tres, resultadoDual())

        assertNotNull(cache.obtener(uno))
        assertNull(cache.obtener(dos))
        assertNotNull(cache.obtener(tres))
    }

    @Test
    fun `un archivo corrupto se trata como cache vacia`() = runBlocking {
        val (cache, archivo) = cache()
        archivo.writeText("esto no es json {{{")

        assertNull(cache.obtener(stream(infoHash = "abc123", fileIdx = 0)))

        // Y se puede seguir guardando encima.
        val stream = stream(infoHash = "abc123", fileIdx = 0)
        cache.guardar(stream, resultadoDual())
        assertNotNull(cache.obtener(stream))
    }

    @Test
    fun `moviehash suma tamano y bloques little endian`() {
        val cabecera = ByteArray(MovieHash.TAMANO_BLOQUE)
        val cola = ByteArray(MovieHash.TAMANO_BLOQUE)
        // Archivo de 128 KB todo a cero: la huella es el tamaño.
        assertEquals(
            "0000000000020000",
            MovieHash.calcular(cabecera, cola, MovieHash.TAMANO_MINIMO),
        )

        cabecera[0] = 1 // +1 en el primer entero little-endian.
        cola[8] = 2 // +2 en el segundo entero de la cola.
        assertEquals(
            "0000000000020003",
            MovieHash.calcular(cabecera, cola, MovieHash.TAMANO_MINIMO),
        )

        assertTrue(MovieHash.calcular(cabecera, cola, 1000) == null)
        assertTrue(MovieHash.calcular(ByteArray(10), cola, MovieHash.TAMANO_MINIMO) == null)
    }

    @Test
    fun `probable por subtitulos se cachea con su evidencia`() = runBlocking {
        val (cache, archivo) = cache()
        val stream = stream(infoHash = "abc123", fileIdx = 0)
        val proxy = ResultadoProxySubtitulos(
            puntuacion = 24, puntosPeninsulares = 24, puntosLatinos = 0,
            lineasAnalizadas = 45, marcadoresPeninsulares = 10,
            marcadoresLatinos = 0,
        )
        cache.guardar(
            stream,
            resultadoDual().copy(
                veredicto = VeredictoContenedor.CASTELLANO_PROBABLE_SUBTITULOS,
                resultadoProxy = proxy,
            ),
        )

        val recuperado = CacheVeredictos(archivo, 100).obtener(stream)

        assertNotNull(recuperado)
        assertEquals(
            VeredictoContenedor.CASTELLANO_PROBABLE_SUBTITULOS,
            recuperado!!.veredicto,
        )
        assertEquals(24, recuperado.resultadoProxy?.puntuacion)
    }

    @Test
    fun `ambiguo sin proxy completado no se cachea`() = runBlocking {
        val (cache, _) = cache()
        val stream = stream(infoHash = "abc123", fileIdx = 0)

        cache.guardar(
            stream,
            resultadoDual().copy(
                veredicto = VeredictoContenedor.ESPANOL_AMBIGUO,
                proxyCompletado = false,
            ),
        )

        assertNull(cache.obtener(stream))
    }

    private fun stream(
        infoHash: String?,
        fileIdx: Int?,
        url: String = "https://debrid.example/pelicula.mkv",
        videoHash: String? = null,
        videoSize: Long? = null,
    ): Stream = Stream(
        name = "Fuente de prueba",
        title = null,
        description = null,
        url = url,
        ytId = null,
        infoHash = infoHash,
        fileIdx = fileIdx,
        externalUrl = null,
        behaviorHints = StreamBehaviorHints(
            notWebReady = null,
            bingeGroup = null,
            countryWhitelist = null,
            proxyHeaders = null,
            videoHash = videoHash,
            videoSize = videoSize,
            filename = "pelicula.mkv",
        ),
        addonName = "AddonPrueba",
        addonLogo = null,
    )
}
