package io.github.mrsantazos.mp4agif

import java.io.File
import java.io.RandomAccessFile

/** Cambia la fecha de creación de un MP4 o MOV sin volver a escribirlo. */
object Mp4Date {
    private const val SECONDS_1904_TO_1970 = 2_082_844_800L
    private const val MOOV = 0x6d6f6f76
    private const val MVHD = 0x6d766864

    /** Devuelve false, sin tocar el archivo, si no es un MP4. */
    fun set(file: File, millis: Long): Boolean = RandomAccessFile(file, "rw").use { data ->
        val moov = find(data, MOOV, 0, data.length()) ?: return false
        val mvhd = find(data, MVHD, moov.first, moov.last + 1) ?: return false
        val seconds = millis / 1000 + SECONDS_1904_TO_1970
        data.seek(mvhd.first)
        val version = data.readByte().toInt()
        data.seek(mvhd.first + 4)
        // creación y modificación, seguidas
        repeat(2) { if (version == 1) data.writeLong(seconds) else data.writeInt(seconds.toInt()) }
        true
    }

    /** El contenido de la primera caja de ese tipo entre dos posiciones. */
    private fun find(data: RandomAccessFile, type: Int, start: Long, end: Long): LongRange? {
        var at = start
        while (at + 8 <= end) {
            data.seek(at)
            val short = data.readInt().toLong() and 0xffffffffL
            val found = data.readInt()
            val header = if (short == 1L) 16 else 8
            val size = when (short) {
                0L -> end - at
                1L -> if (at + 16 <= end) data.readLong() else return null
                else -> short
            }
            if (size < header || size > end - at) return null
            if (found == type) return if (size >= header + 20) at + header until at + size else null
            at += size
        }
        return null
    }
}
