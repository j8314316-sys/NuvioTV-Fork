package com.nuvio.tv.castellano

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VeredictoContenedorTest {

    @Test
    fun `es-ES confirma castellano aunque Language diga spa`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "spa", idiomaBcp47 = "es-ES"),
        )
        assertEquals(
            VeredictoContenedor.CASTELLANO_CONFIRMADO,
            DeduccionVeredicto.deducir(inventario),
        )
    }

    @Test
    fun `nombre Castellano confirma una pista spa sin BCP47`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "spa", nombre = "Castellano 5.1"),
        )
        assertEquals(
            VeredictoContenedor.CASTELLANO_CONFIRMADO,
            DeduccionVeredicto.deducir(inventario),
        )
    }

    @Test
    fun `castellano y latino conviviendo es dual`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "spa", idiomaBcp47 = "es-ES"),
            pista(numero = 3, idioma = "spa", idiomaBcp47 = "es-419"),
        )
        assertEquals(
            VeredictoContenedor.DUAL_CON_CASTELLANO,
            DeduccionVeredicto.deducir(inventario),
        )
        assertEquals(2, DeduccionVeredicto.pistaRecomendada(inventario)?.numero)
    }

    @Test
    fun `spa sin marcar junto a latino explicito se deduce castellano`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "spa", nombre = "Spanish"),
            pista(numero = 3, idioma = "spa", nombre = "Latino"),
        )
        assertEquals(
            VeredictoContenedor.ESPANOL_DEDUCIDO,
            DeduccionVeredicto.deducir(inventario),
        )
        assertEquals(2, DeduccionVeredicto.pistaRecomendada(inventario)?.numero)
    }

    @Test
    fun `spa sin ninguna marca es ambiguo`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "spa", nombre = "Spanish"),
        )
        assertEquals(
            VeredictoContenedor.ESPANOL_AMBIGUO,
            DeduccionVeredicto.deducir(inventario),
        )
    }

    @Test
    fun `BCP47 latino manda sobre el nombre Castellano`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "spa", idiomaBcp47 = "es-MX", nombre = "Castellano"),
        )
        assertEquals(
            VeredictoContenedor.SOLO_LATINO,
            DeduccionVeredicto.deducir(inventario),
        )
        assertNull(DeduccionVeredicto.pistaRecomendada(inventario))
    }

    @Test
    fun `sin pistas en espanol es sin espanol`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "eng", nombre = "English"),
            pista(numero = 3, idioma = "jpn", nombre = "Japanese"),
        )
        assertEquals(
            VeredictoContenedor.SIN_ESPANOL,
            DeduccionVeredicto.deducir(inventario),
        )
    }

    @Test
    fun `un comentario en espanol no cuenta como audio principal`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "eng", nombre = "English"),
            pista(numero = 3, idioma = "spa", idiomaBcp47 = "es-ES", comentario = true),
        )
        assertEquals(
            VeredictoContenedor.SIN_ESPANOL,
            DeduccionVeredicto.deducir(inventario),
        )
    }

    @Test
    fun `idioma indeterminado con nombre Castellano confirma`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "und", nombre = "Castellano"),
        )
        assertEquals(
            VeredictoContenedor.CASTELLANO_CONFIRMADO,
            DeduccionVeredicto.deducir(inventario),
        )
    }

    @Test
    fun `un nombre que contiene lat como subcadena no es latino`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "spa", nombre = "Relato en espanol"),
        )
        assertEquals(
            VeredictoContenedor.ESPANOL_AMBIGUO,
            DeduccionVeredicto.deducir(inventario),
        )
    }

    @Test
    fun `la recomendada prefiere mas canales entre castellano`() {
        val inventario = inventario(
            pista(numero = 2, idioma = "spa", idiomaBcp47 = "es-ES", canales = 2),
            pista(numero = 3, idioma = "spa", idiomaBcp47 = "es-ES", canales = 6),
        )
        assertEquals(3, DeduccionVeredicto.pistaRecomendada(inventario)?.numero)
    }

    private fun inventario(vararg pistas: PistaContenedor): InventarioContenedor =
        InventarioContenedor(pistas = pistas.toList())

    private fun pista(
        numero: Int,
        idioma: String? = null,
        idiomaBcp47: String? = null,
        nombre: String? = null,
        canales: Int? = 6,
        comentario: Boolean = false,
    ): PistaContenedor = PistaContenedor(
        numero = numero,
        uid = numero.toLong(),
        tipo = TipoPista.AUDIO,
        codecId = "A_EAC3",
        nombre = nombre,
        idioma = idioma,
        idiomaBcp47 = idiomaBcp47,
        esDefault = false,
        esForzada = false,
        esOriginal = false,
        esComentario = comentario,
        canales = canales,
    )
}
