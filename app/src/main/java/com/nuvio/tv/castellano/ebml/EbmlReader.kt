package com.nuvio.tv.castellano.ebml

/**
 * Lector EBML mínimo sobre una ventana de bytes en memoria.
 *
 * Kotlin puro, sin dependencias de Android: es la base del probing
 * quirúrgico de la Fase 1 (ver DISENO_FASE1_EBML.md). No lanza
 * excepciones ante datos malformados o truncados; devuelve `null`
 * para que el llamador lo trate como resultado no concluyente.
 *
 * Las posiciones son relativas al inicio de [bytes]. [baseOffset] es
 * el offset absoluto de la ventana dentro del archivo y solo se usa
 * para convertir posiciones relativas a absolutas.
 */
class EbmlReader(
    private val bytes: ByteArray,
    val baseOffset: Long = 0L,
) {
    /** Posición de lectura relativa al inicio de la ventana. */
    var position: Int = 0
        private set

    val size: Int get() = bytes.size

    fun hasRemaining(): Boolean = position < bytes.size

    fun seekTo(relativePosition: Int) {
        position = relativePosition.coerceIn(0, bytes.size)
    }

    /**
     * Cabecera de un elemento EBML ya leída.
     *
     * @property id identificador del elemento, con el bit marcador
     *   incluido (p. ej. Segment = 0x18538067).
     * @property dataStart posición relativa donde empiezan los datos.
     * @property dataSize tamaño de los datos, o `null` si el elemento
     *   declara tamaño desconocido (vint con todos los bits a 1),
     *   habitual en Segment y Cluster.
     */
    data class Element(
        val id: Long,
        val dataStart: Int,
        val dataSize: Long?,
    ) {
        /** Posición relativa justo después de los datos, si se conoce. */
        val dataEnd: Long? get() = dataSize?.let { dataStart + it }

        val hasUnknownSize: Boolean get() = dataSize == null
    }

    /**
     * Lee la cabecera del siguiente elemento y deja [position] al
     * inicio de sus datos. Devuelve `null` si no quedan bytes
     * suficientes o la codificación no es válida.
     */
    fun readElementHeader(): Element? {
        val id = readId() ?: return null
        val dataSize = readDataSize() ?: return null
        return Element(id = id, dataStart = position, dataSize = dataSize.value)
    }

    /** Lee un ID de elemento (1-4 bytes, bit marcador incluido). */
    fun readId(): Long? {
        if (position >= bytes.size) return null
        val first = bytes[position].toInt() and 0xFF
        val length = vintLength(first) ?: return null
        if (length > 4 || position + length > bytes.size) return null
        var value = 0L
        repeat(length) { i ->
            value = (value shl 8) or (bytes[position + i].toLong() and 0xFF)
        }
        position += length
        return value
    }

    private class DataSize(val value: Long?)

    /**
     * Lee un tamaño de datos (vint de 1-8 bytes, bit marcador fuera).
     * Devuelve un [DataSize] con valor `null` para tamaño desconocido,
     * o `null` a secas si la codificación no es válida o está truncada.
     */
    private fun readDataSize(): DataSize? {
        if (position >= bytes.size) return null
        val first = bytes[position].toInt() and 0xFF
        val length = vintLength(first) ?: return null
        if (position + length > bytes.size) return null

        var value = (first and (0xFF shr length)).toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (bytes[position + i].toLong() and 0xFF)
        }
        position += length

        // Todos los bits de datos a 1 = tamaño desconocido.
        val unknownMarker = (1L shl (7 * length)) - 1
        return DataSize(if (value == unknownMarker) null else value)
    }

    /** Salta los datos de [element]. Falso si no se puede saltar. */
    fun skip(element: Element): Boolean {
        val end = element.dataEnd ?: return false
        if (end > bytes.size) return false
        position = end.toInt()
        return true
    }

    /**
     * Sub-lector acotado a los datos de [element]. Si el elemento se
     * sale de la ventana, el sub-lector cubre lo que haya en ella;
     * si declara tamaño desconocido, cubre hasta el final de la ventana.
     */
    fun subReader(element: Element): EbmlReader {
        val start = element.dataStart.coerceIn(0, bytes.size)
        val end = (element.dataEnd ?: bytes.size.toLong())
            .coerceIn(start.toLong(), bytes.size.toLong())
            .toInt()
        return EbmlReader(
            bytes = bytes.copyOfRange(start, end),
            baseOffset = baseOffset + start,
        )
    }

    /** Entero sin signo de 0-8 bytes. `null` si no cabe o no está entero en la ventana. */
    fun readUint(element: Element): Long? {
        val data = elementBytes(element) ?: return null
        if (data.size > 8) return null
        var value = 0L
        for (b in data) {
            value = (value shl 8) or (b.toLong() and 0xFF)
        }
        return value
    }

    /** Cadena UTF-8 sin nulos finales. `null` si no está entera en la ventana. */
    fun readString(element: Element): String? {
        val data = elementBytes(element) ?: return null
        return String(data, Charsets.UTF_8).trimEnd('\u0000').trim()
    }

    /** Flotante de 4 u 8 bytes (p. ej. Duration). `null` si no cabe. */
    fun readFloat(element: Element): Double? {
        val data = elementBytes(element) ?: return null
        return when (data.size) {
            4 -> java.lang.Float.intBitsToFloat(
                data.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) },
            ).toDouble()
            8 -> java.lang.Double.longBitsToDouble(
                data.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) },
            )
            else -> null
        }
    }

    /** Bytes crudos del elemento. `null` si no está entero en la ventana. */
    fun readBytes(element: Element): ByteArray? = elementBytes(element)

    private fun elementBytes(element: Element): ByteArray? {
        val end = element.dataEnd ?: return null
        if (element.dataStart < 0 || end > bytes.size || end < element.dataStart) return null
        return bytes.copyOfRange(element.dataStart, end.toInt())
    }

    companion object {
        /**
         * Longitud de un vint según su primer byte: el número de ceros
         * a la izquierda más uno. `null` si el byte es 0 (inválido).
         */
        fun vintLength(firstByte: Int): Int? {
            if (firstByte == 0) return null
            var mask = 0x80
            var length = 1
            while (firstByte and mask == 0) {
                mask = mask shr 1
                length++
            }
            return length
        }
    }
}
