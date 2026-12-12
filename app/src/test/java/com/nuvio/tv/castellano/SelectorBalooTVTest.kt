package com.nuvio.tv.castellano

import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectorBalooTVTest {

    @Test
    fun `sin veredictos se mantiene el comportamiento por metadatos`() {
        val castellano = stream("Pelicula Castellano 1080p")
        val ambiguo = stream("Pelicula Spanish 1080p")
        val latino = stream("Pelicula Latino 1080p")

        val ordenados = SelectorBalooTV.filtrarYOrdenarStreams(
            listOf(ambiguo, latino, castellano),
            CastellanoMode.SOLO_CASTELLANO,
        )

        assertEquals(listOf(castellano, ambiguo), ordenados)
    }

    @Test
    fun `veredicto solo latino descarta aunque el nombre diga Castellano`() {
        val falsoCastellano = stream("Pelicula Castellano 1080p")
        val ambiguo = stream("Pelicula Spanish 1080p")

        val ordenados = SelectorBalooTV.filtrarYOrdenarStreams(
            listOf(falsoCastellano, ambiguo),
            CastellanoMode.SOLO_CASTELLANO,
            veredictos = mapOf(
                falsoCastellano.stableKey() to VeredictoContenedor.SOLO_LATINO,
            ),
        )

        assertEquals(listOf(ambiguo), ordenados)
    }

    @Test
    fun `veredicto confirmado rescata un nombre marcado latino`() {
        val nombreLatino = stream("Pelicula Latino 1080p")

        val ordenados = SelectorBalooTV.filtrarYOrdenarStreams(
            listOf(nombreLatino),
            CastellanoMode.SOLO_CASTELLANO,
            veredictos = mapOf(
                nombreLatino.stableKey() to VeredictoContenedor.CASTELLANO_CONFIRMADO,
            ),
        )

        assertEquals(listOf(nombreLatino), ordenados)
    }

    @Test
    fun `confirmado por contenedor queda sobre confirmado por nombre`() {
        val porNombre = stream("Pelicula Castellano 2160p")
        val porContenedor = stream("Pelicula Spanish 720p")

        val ordenados = SelectorBalooTV.filtrarYOrdenarStreams(
            listOf(porNombre, porContenedor),
            CastellanoMode.SOLO_CASTELLANO,
            veredictos = mapOf(
                porContenedor.stableKey() to VeredictoContenedor.CASTELLANO_CONFIRMADO,
            ),
        )

        assertEquals(listOf(porContenedor, porNombre), ordenados)
    }

    @Test
    fun `en Preferir el solo latino se queda al fondo`() {
        val latino = stream("Pelicula Spanish 2160p")
        val ambiguo = stream("Pelicula Spanish 720p")

        val ordenados = SelectorBalooTV.filtrarYOrdenarStreams(
            listOf(latino, ambiguo),
            CastellanoMode.PREFERIR_CASTELLANO,
            veredictos = mapOf(
                latino.stableKey() to VeredictoContenedor.SOLO_LATINO,
            ),
        )

        assertEquals(listOf(ambiguo, latino), ordenados)
    }

    @Test
    fun `sin espanol por contenedor sale en Solo y se queda en VOSE`() {
        val sinEspanol = stream("Pelicula Castellano 1080p")
        val veredictos = mapOf(
            sinEspanol.stableKey() to VeredictoContenedor.SIN_ESPANOL,
        )

        assertTrue(
            SelectorBalooTV.filtrarYOrdenarStreams(
                listOf(sinEspanol), CastellanoMode.SOLO_CASTELLANO,
                veredictos = veredictos,
            ).isEmpty(),
        )
        assertEquals(
            listOf(sinEspanol),
            SelectorBalooTV.filtrarYOrdenarStreams(
                listOf(sinEspanol), CastellanoMode.VOSE,
                veredictos = veredictos,
            ),
        )
    }

    @Test
    fun `ambiguo para probing solo si los metadatos son ambiguos`() {
        assertTrue(SelectorBalooTV.esAmbiguoParaProbing(stream("Pelicula Spanish 1080p")))
        assertTrue(!SelectorBalooTV.esAmbiguoParaProbing(stream("Pelicula Castellano 1080p")))
        assertTrue(!SelectorBalooTV.esAmbiguoParaProbing(stream("Pelicula Latino 1080p")))
    }

    @Test
    fun `probable castellano por subtitulos queda entre ambiguo y confirmado por nombre`() {
        val confirmadoNombre = stream("Pelicula Castellano 720p")
        val probable = stream("Pelicula Spanish 720p")
        val ambiguo = stream("Pelicula Spanish 2160p")

        val ordenados = SelectorBalooTV.filtrarYOrdenarStreams(
            listOf(ambiguo, probable, confirmadoNombre),
            CastellanoMode.SOLO_CASTELLANO,
            veredictos = mapOf(
                probable.stableKey() to
                    VeredictoContenedor.CASTELLANO_PROBABLE_SUBTITULOS,
                ambiguo.stableKey() to VeredictoContenedor.ESPANOL_AMBIGUO,
            ),
        )

        assertEquals(listOf(confirmadoNombre, probable, ambiguo), ordenados)
    }

    @Test
    fun `probable latino se hunde pero no desaparece en Solo`() {
        val probableLatino = stream("Pelicula Spanish 2160p")
        val ambiguo = stream("Pelicula Spanish 720p")

        val ordenados = SelectorBalooTV.filtrarYOrdenarStreams(
            listOf(probableLatino, ambiguo),
            CastellanoMode.SOLO_CASTELLANO,
            veredictos = mapOf(
                probableLatino.stableKey() to
                    VeredictoContenedor.LATINO_PROBABLE_SUBTITULOS,
                ambiguo.stableKey() to VeredictoContenedor.ESPANOL_AMBIGUO,
            ),
        )

        assertEquals(listOf(ambiguo, probableLatino), ordenados)
        // Y si es la única fuente, sigue estando.
        assertEquals(
            listOf(probableLatino),
            SelectorBalooTV.filtrarYOrdenarStreams(
                listOf(probableLatino),
                CastellanoMode.SOLO_CASTELLANO,
                veredictos = mapOf(
                    probableLatino.stableKey() to
                        VeredictoContenedor.LATINO_PROBABLE_SUBTITULOS,
                ),
            ),
        )
    }

    @Test
    fun `el proxy solo transforma el veredicto ambiguo`() {
        val peninsular = ResultadoProxySubtitulos(
            puntuacion = 20, puntosPeninsulares = 20, puntosLatinos = 0,
            lineasAnalizadas = 40, marcadoresPeninsulares = 8,
            marcadoresLatinos = 0,
        )
        val latino = ResultadoProxySubtitulos(
            puntuacion = -20, puntosPeninsulares = 0, puntosLatinos = 20,
            lineasAnalizadas = 40, marcadoresPeninsulares = 0,
            marcadoresLatinos = 8,
        )

        assertEquals(
            VeredictoContenedor.CASTELLANO_PROBABLE_SUBTITULOS,
            VeredictoContenedor.ESPANOL_AMBIGUO.conProxySubtitulos(peninsular),
        )
        assertEquals(
            VeredictoContenedor.LATINO_PROBABLE_SUBTITULOS,
            VeredictoContenedor.ESPANOL_AMBIGUO.conProxySubtitulos(latino),
        )
        // Un veredicto fuerte nunca lo rebaja el proxy.
        assertEquals(
            VeredictoContenedor.CASTELLANO_CONFIRMADO,
            VeredictoContenedor.CASTELLANO_CONFIRMADO.conProxySubtitulos(latino),
        )
        assertEquals(
            VeredictoContenedor.SOLO_LATINO,
            VeredictoContenedor.SOLO_LATINO.conProxySubtitulos(peninsular),
        )
    }

    @Test
    fun `desactivado devuelve la lista tal cual`() {
        val latino = stream("Pelicula Latino 1080p")
        val ambiguo = stream("Pelicula Spanish 720p")

        val ordenados = SelectorBalooTV.filtrarYOrdenarStreams(
            listOf(latino, ambiguo),
            CastellanoMode.DESACTIVADO,
            veredictos = mapOf(
                latino.stableKey() to VeredictoContenedor.SOLO_LATINO,
            ),
        )

        assertEquals(listOf(latino, ambiguo), ordenados)
    }

    private fun stream(nombre: String): Stream = Stream(
        name = nombre,
        title = null,
        description = null,
        url = "https://debrid.example/${nombre.hashCode()}.mkv",
        ytId = null,
        infoHash = null,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = StreamBehaviorHints(
            notWebReady = null,
            bingeGroup = null,
            countryWhitelist = null,
            proxyHeaders = null,
            filename = "$nombre.mkv",
        ),
        addonName = "AddonPrueba",
        addonLogo = null,
    )
}
