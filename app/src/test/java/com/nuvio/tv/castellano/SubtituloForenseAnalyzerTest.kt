package com.nuvio.tv.castellano

import com.nuvio.tv.castellano.ResultadoProxySubtitulos.Tendencia
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtituloForenseAnalyzerTest {

    @Test
    fun `dialogo peninsular se detecta`() {
        val resultado = SubtituloForenseAnalyzer.analizar(
            listOf(
                "¿Vosotros qué hacéis aquí?",
                "Os dije que no vinierais en coche.",
                "Vale, tío, ahora cojo el móvil y os llamo.",
                "Joder, se ha roto el ordenador otra vez.",
                "Si queréis, miráis vuestras zapatillas y salís.",
            ),
        )

        assertEquals(Tendencia.PENINSULAR, resultado.tendencia)
        assertTrue(resultado.puntuacion >= ResultadoProxySubtitulos.UMBRAL_PUNTOS)
        assertEquals(0, resultado.puntosLatinos)
    }

    @Test
    fun `dialogo latino con voseo se detecta`() {
        val resultado = SubtituloForenseAnalyzer.analizar(
            listOf(
                "¿Vos tenés el celular, wey?",
                "Mirá, boludo, no manches con eso.",
                "Ahorita te llamo a la computadora de la chamba.",
                "Decime qué querés y vení para acá.",
            ),
        )

        assertEquals(Tendencia.LATINO, resultado.tendencia)
        assertTrue(resultado.puntuacion <= -ResultadoProxySubtitulos.UMBRAL_PUNTOS)
    }

    @Test
    fun `dialogo neutro no opina`() {
        val resultado = SubtituloForenseAnalyzer.analizar(
            listOf(
                "No puedo creer lo que pasó anoche.",
                "Tenemos que salir de aquí cuanto antes.",
                "Ella siempre supo la verdad.",
                "El tren llega a las ocho en punto.",
                "Nunca volveré a este lugar.",
            ),
        )

        assertEquals(Tendencia.INDETERMINADO, resultado.tendencia)
        assertEquals(0, resultado.puntuacion)
    }

    @Test
    fun `ustedes formal no basta para opinar latino`() {
        val lineas = (1..25).map {
            "Ustedes tienen que esperar aquí, por favor. Pasen ustedes primero."
        }

        val resultado = SubtituloForenseAnalyzer.analizar(lineas)

        assertEquals(Tendencia.INDETERMINADO, resultado.tendencia)
        assertTrue(resultado.puntosLatinos < ResultadoProxySubtitulos.UMBRAL_PUNTOS)
    }

    @Test
    fun `evidencia mezclada no opina`() {
        val resultado = SubtituloForenseAnalyzer.analizar(
            listOf(
                "¿Vosotros qué hacéis con el coche?",
                "Os lo dije, joder, vale ya.",
                "¿Tenés el celular, wey?",
                "Mirá, boludo, ahorita vengo.",
            ),
        )

        assertEquals(Tendencia.INDETERMINADO, resultado.tendencia)
        assertTrue(resultado.puntosPeninsulares > 0)
        assertTrue(resultado.puntosLatinos > 0)
    }

    @Test
    fun `creditos de estudio refuerzan pero no deciden solos`() {
        val dialogoNeutro = listOf(
            "Tenemos que salir de aquí cuanto antes.",
            "Ella siempre supo la verdad.",
        )

        val soloCreditos = SubtituloForenseAnalyzer.analizar(
            dialogoNeutro,
            lineasCreditos = listOf("Doblaje realizado en Tecnison, Madrid"),
        )
        assertEquals(Tendencia.INDETERMINADO, soloCreditos.tendencia)

        val conDialogo = SubtituloForenseAnalyzer.analizar(
            dialogoNeutro + "¿Vosotros venís en coche?",
            lineasCreditos = listOf("Doblaje realizado en Tecnison, Madrid"),
        )
        assertEquals(Tendencia.PENINSULAR, conDialogo.tendencia)
    }

    @Test
    fun `pais no cuenta como desinencia de vosotros`() {
        val resultado = SubtituloForenseAnalyzer.analizar(
            listOf(
                "Este país es enorme y aquel país también.",
                "El país de nunca jamás no existe.",
            ),
        )

        assertEquals(0, resultado.puntosPeninsulares)
        assertEquals(Tendencia.INDETERMINADO, resultado.tendencia)
    }
}
