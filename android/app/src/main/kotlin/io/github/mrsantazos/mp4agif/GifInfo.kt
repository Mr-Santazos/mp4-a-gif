package io.github.mrsantazos.mp4agif

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** Lo que dice un GIF de sí mismo. centis: lo que dura una vuelta, en centésimas. */
data class GifInfo(val width: Int, val height: Int, val frames: Int, val centis: Int) {
    companion object {
        /** Lo que se ve un GIF de una sola imagen, que no lleva su duración. */
        const val STILL = 300

        /** Lee los tiempos sin descomprimir las imágenes. Falla si no es un GIF o no tiene ninguna imagen entera. */
        fun read(stream: InputStream): GifInfo {
            val input = DataInputStream(stream)
            val header = ByteArray(13).also(input::readFully)
            if (String(header, 0, 3, Charsets.US_ASCII) != "GIF") throw IOException("no es un GIF")
            skipPalette(input, header[10].toInt())
            var frames = 0
            var centis = 0
            var delay = 0
            try {
                while (true) when (val block = input.readUnsignedByte()) {
                    0x3B -> break
                    0x21 -> if (input.readUnsignedByte() == 0xF9) {
                        val control = ByteArray(input.readUnsignedByte()).also(input::readFully)
                        if (control.size >= 3) delay = short(control, 1)
                        skipBlocks(input)
                    } else skipBlocks(input)
                    0x2C -> {
                        val image = ByteArray(9).also(input::readFully)
                        skipPalette(input, image[8].toInt())
                        input.readUnsignedByte()
                        skipBlocks(input)
                        // como los navegadores y ffmpeg: los tiempos imposibles valen una décima
                        centis += if (delay < 2) 10 else delay
                        frames++
                        delay = 0
                    }
                    else -> throw IOException("bloque $block desconocido")
                }
            } catch (e: IOException) {
                // a muchos GIF les falta el final, o llevan basura detrás: vale lo leído hasta ahí
                if (frames == 0) throw e
            }
            if (frames == 0) throw EOFException("no tiene imágenes")
            if (frames == 1) centis = maxOf(centis, STILL)
            return GifInfo(short(header, 6), short(header, 8), frames, centis)
        }

        private fun short(bytes: ByteArray, at: Int) = (bytes[at].toInt() and 255) or (bytes[at + 1].toInt() and 255 shl 8)

        private fun skipPalette(input: DataInputStream, flags: Int) {
            if (flags and 0x80 != 0) input.readFully(ByteArray(3 shl ((flags and 7) + 1)))
        }

        private fun skipBlocks(input: DataInputStream) {
            val data = ByteArray(255)
            while (true) {
                val size = input.readUnsignedByte()
                if (size == 0) return
                input.readFully(data, 0, size)
            }
        }
    }
}
