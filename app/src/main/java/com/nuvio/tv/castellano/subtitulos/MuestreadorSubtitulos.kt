package com.nuvio.tv.castellano.subtitulos

import com.nuvio.tv.castellano.MarcadoresIdioma
import com.nuvio.tv.castellano.PistaContenedor
import com.nuvio.tv.castellano.TipoPista
import com.nuvio.tv.castellano.ebml.ExtractorBloques
import com.nuvio.tv.castellano.ebml.FuenteRangos
import com.nuvio.tv.castellano.ebml.MatroskaCuesParser
import com.nuvio.tv.castellano.ebml.PuntoCue
import com.nuvio.tv.castellano.ebml.ResultadoInspeccion
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.Inflater

/** Líneas recogidas de una pista de subtítulos y coste de recogerlas. */
data class MuestraSubtitulos(
    val lineasDialogo: List<String>,
    /** Muestra del final del archivo, para créditos de estudio. */
    val lineasCreditos: List<String>,
    val numeroPista: Int,
    val peticiones: Int,
    val bytesLeidos: Int,
) {
    val caracteresDialogo: Int get() = lineasDialogo.sumOf { it.length }

    /** Muestra suficiente para que el analizador opine. */
    val esSuficiente: Boolean
        get() = lineasDialogo.size >= MIN_LINEAS || caracteresDialogo >= MIN_CARACTERES

    companion object {
        const val MIN_LINEAS = 40
        const val MIN_CARACTERES = 4_000
    }
}

/**
 * Fase 2, paso 2: muestrear diálogo de la pista de subtítulos en
 * español de un archivo ya inspeccionado, vía índice Cues y ventanas
 * de Cluster, con sub-presupuesto propio. Devuelve `null` si no hay
 * pista de texto aprovechable o no hay Cues; una muestra insuficiente
 * se devuelve tal cual y el analizador decide no opinar.
 */
class MuestreadorSubtitulos(
    private val cuesParser: MatroskaCuesParser = MatroskaCuesParser(),
    private val maxPeticiones: Int = MAX_PETICIONES,
    private val maxBytes: Int = MAX_BYTES,
    private val ventanaClusterBytes: Int = VENTANA_CLUSTER_BYTES,
) {

    suspend fun muestrear(
        fuente: FuenteRangos,
        inspeccion: ResultadoInspeccion,
    ): MuestraSubtitulos? {
        val pista = elegirPista(inspeccion) ?: return null
        val fuenteConPresupuesto = FuenteConPresupuesto(fuente, maxPeticiones, maxBytes)

        val puntos = cuesParser.leerCues(fuenteConPresupuesto, inspeccion)
        if (puntos.isEmpty()) return null

        val duracionMs = inspeccion.duracionMs
            ?: puntos.maxOf { it.tiempoMs }.takeIf { it > 0 }
            ?: return null

        val lineasDialogo = mutableListOf<String>()
        val clustersVisitados = mutableSetOf<Long>()
        // Primero el centro: si un solo Cluster da muestra suficiente,
        // no se gastan más peticiones.
        for (fraccion in FRACCIONES_DIALOGO) {
            if (lineasDialogo.size >= MuestraSubtitulos.MIN_LINEAS ||
                lineasDialogo.sumOf { it.length } >= MuestraSubtitulos.MIN_CARACTERES
            ) {
                break
            }
            val punto = puntoCercano(puntos, (duracionMs * fraccion).toLong()) ?: continue
            if (!clustersVisitados.add(punto.posicionCluster)) continue
            lineasDialogo += leerLineasEnPunto(
                fuenteConPresupuesto, inspeccion, pista, punto,
            )
        }

        // Créditos de estudio al final, solo si queda presupuesto y la
        // muestra de diálogo ya es aprovechable.
        val lineasCreditos = if (
            lineasDialogo.isNotEmpty() && fuenteConPresupuesto.quedaPresupuesto()
        ) {
            val puntoFinal = puntoCercano(puntos, (duracionMs * FRACCION_CREDITOS).toLong())
            if (puntoFinal != null && clustersVisitados.add(puntoFinal.posicionCluster)) {
                leerLineasEnPunto(fuenteConPresupuesto, inspeccion, pista, puntoFinal)
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }

        return MuestraSubtitulos(
            lineasDialogo = lineasDialogo.distinct(),
            lineasCreditos = lineasCreditos.distinct(),
            numeroPista = pista.numero,
            peticiones = fuenteConPresupuesto.peticiones,
            bytesLeidos = fuenteConPresupuesto.bytesLeidos,
        )
    }

    /**
     * Pista de subtítulos de texto en español, no forzada ni de
     * comentarios. Los forzados solo traducen carteles: no dan diálogo.
     */
    /** ¿Hay pista de subtítulos de texto en español que muestrear? */
    fun tienePistaAprovechable(inspeccion: ResultadoInspeccion): Boolean =
        elegirPista(inspeccion) != null

    internal fun elegirPista(inspeccion: ResultadoInspeccion): PistaContenedor? =
        inspeccion.inventario.pistas
            .filter { pista ->
                pista.tipo == TipoPista.SUBTITULOS &&
                    !pista.esForzada &&
                    !pista.esComentario &&
                    pista.codecId?.uppercase() in CODECS_TEXTO &&
                    esPistaEspanol(pista)
            }
            .sortedByDescending { it.esDefault }
            .firstOrNull()

    private fun esPistaEspanol(pista: PistaContenedor): Boolean {
        if (MarcadoresIdioma.esCodigoEspanol(pista.idiomaEfectivo)) return true
        // Sin idioma declarado, el nombre puede bastar ("Español", "Spanish").
        if (!MarcadoresIdioma.esCodigoIndeterminado(pista.idiomaEfectivo)) return false
        val tokens = MarcadoresIdioma.tokens(pista.nombre ?: return false)
        return tokens.any { it in TOKENS_ESPANOL } ||
            MarcadoresIdioma.esNombreCastellano(pista.nombre) ||
            MarcadoresIdioma.esNombreLatino(pista.nombre)
    }

    private fun puntoCercano(puntos: List<PuntoCue>, tiempoMs: Long): PuntoCue? =
        puntos.minByOrNull { kotlin.math.abs(it.tiempoMs - tiempoMs) }

    private suspend fun leerLineasEnPunto(
        fuente: FuenteRangos,
        inspeccion: ResultadoInspeccion,
        pista: PistaContenedor,
        punto: PuntoCue,
    ): List<String> {
        val inicio = inspeccion.segmentDataStart + punto.posicionCluster +
            (punto.posicionRelativa ?: 0L)
        val ventana = fuente.leer(inicio, ventanaClusterBytes)
        if (ventana.isEmpty()) return emptyList()
        return ExtractorBloques.extraer(ventana, pista.numero)
            .flatMap { frame -> decodificarFrame(frame.datos, pista) }
    }

    private fun decodificarFrame(datos: ByteArray, pista: PistaContenedor): List<String> {
        val bytes = if (pista.compresionZlib) {
            inflar(datos) ?: return emptyList()
        } else {
            datos
        }
        var texto = decodificarTexto(bytes)
        if (pista.codecId?.uppercase() in CODECS_ASS) {
            // Payload ASS: ReadOrder,Layer,Style,Name,MarginL,MarginR,
            // MarginV,Effect,Text. El texto sigue a la octava coma.
            val indice = texto.indexOfNth(',', 8)
            if (indice >= 0) texto = texto.substring(indice + 1)
            texto = texto.replace(REGEX_OVERRIDE_ASS, " ")
        }
        return texto
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ")
            .replace(REGEX_ETIQUETAS_HTML, " ")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun inflar(datos: ByteArray): ByteArray? = try {
        val inflater = Inflater()
        inflater.setInput(datos)
        val salida = ByteArray(MAX_BYTES_FRAME_INFLADO)
        val escritos = inflater.inflate(salida)
        inflater.end()
        if (escritos <= 0) null else salida.copyOf(escritos)
    } catch (e: Exception) {
        null
    }

    /** UTF-8 estricto, con caída a Windows-1252 para pistas antiguas. */
    private fun decodificarTexto(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: Exception) {
        String(bytes, Charset.forName("windows-1252"))
    }

    private fun String.indexOfNth(caracter: Char, n: Int): Int {
        var encontrados = 0
        for (i in indices) {
            if (this[i] == caracter) {
                encontrados++
                if (encontrados == n) return i
            }
        }
        return -1
    }

    /**
     * Cuenta peticiones y bytes del muestreo y corta al llegar al
     * sub-presupuesto: devuelve vacío en vez de seguir gastando.
     */
    private class FuenteConPresupuesto(
        private val delegada: FuenteRangos,
        private val maxPeticiones: Int,
        private val maxBytes: Int,
    ) : FuenteRangos {
        var peticiones = 0
            private set
        var bytesLeidos = 0
            private set

        override val tamanoTotal: Long? get() = delegada.tamanoTotal

        fun quedaPresupuesto(): Boolean =
            peticiones < maxPeticiones && bytesLeidos < maxBytes

        override suspend fun leer(inicio: Long, longitud: Int): ByteArray {
            if (!quedaPresupuesto()) return ByteArray(0)
            val longitudPermitida = minOf(longitud, maxBytes - bytesLeidos)
            val datos = delegada.leer(inicio, longitudPermitida)
            peticiones++
            bytesLeidos += datos.size
            return datos
        }
    }

    companion object {
        // Cues (cabecera + elemento) + hasta 3 Clusters de diálogo +
        // 1 de créditos. El tope que protege la cuota debrid es el de
        // bytes; las peticiones solo evitan ráfagas.
        const val MAX_PETICIONES = 6
        const val MAX_BYTES = 768 * 1024
        const val VENTANA_CLUSTER_BYTES = 192 * 1024
        private const val MAX_BYTES_FRAME_INFLADO = 64 * 1024
        private val FRACCIONES_DIALOGO = listOf(0.50, 0.35, 0.65)
        private const val FRACCION_CREDITOS = 0.98
        private val CODECS_TEXTO = setOf(
            "S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA", "S_TEXT/ASCII",
        )
        private val CODECS_ASS = setOf("S_TEXT/ASS", "S_TEXT/SSA")
        private val TOKENS_ESPANOL = setOf("espanol", "spanish", "castellano")
        private val REGEX_OVERRIDE_ASS = Regex("""\{[^}]*\}""")
        private val REGEX_ETIQUETAS_HTML = Regex("""<[^>]+>""")
    }
}
