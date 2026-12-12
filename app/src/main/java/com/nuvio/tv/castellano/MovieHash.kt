package com.nuvio.tv.castellano

/**
 * Huella moviehash de OpenSubtitles: tamaño del archivo más la suma
 * de los primeros y últimos 64 KB como enteros little-endian de
 * 64 bits, en 16 dígitos hexadecimales.
 *
 * Solo se calcula cuando falta infoHash (decisión de la Fase 1):
 * con infoHash la identidad ya es estable y la petición extra de la
 * cola del archivo no aporta nada.
 */
object MovieHash {

    const val TAMANO_BLOQUE = 64 * 1024
    const val TAMANO_MINIMO = 128 * 1024L

    /**
     * @param cabecera primeros [TAMANO_BLOQUE] bytes del archivo.
     * @param cola últimos [TAMANO_BLOQUE] bytes del archivo.
     * @param tamanoArchivo tamaño total en bytes.
     * @return la huella, o `null` si el archivo es demasiado pequeño
     *   o los bloques no están completos.
     */
    fun calcular(cabecera: ByteArray, cola: ByteArray, tamanoArchivo: Long): String? {
        if (tamanoArchivo < TAMANO_MINIMO) return null
        if (cabecera.size < TAMANO_BLOQUE || cola.size < TAMANO_BLOQUE) return null

        var hash = tamanoArchivo
        hash += sumarBloque(cabecera)
        hash += sumarBloque(cola)
        return "%016x".format(hash)
    }

    private fun sumarBloque(bloque: ByteArray): Long {
        var suma = 0L
        var i = 0
        while (i < TAMANO_BLOQUE) {
            var valor = 0L
            for (j in 7 downTo 0) {
                valor = (valor shl 8) or (bloque[i + j].toLong() and 0xFF)
            }
            suma += valor
            i += 8
        }
        return suma
    }
}
