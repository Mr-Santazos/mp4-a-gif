package io.github.mrsantazos.mp4agif

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.zip.CRC32

/** Un trozo ya convertido y los fotogramas que ffmpeg dice haber escrito en él. */
class Piece(val file: File, val frames: Int)

/**
 * Une GIF o PNG animados del mismo tamaño sin volver a comprimirlos. El primer fotograma de cada uno tiene que ocupar
 * toda la imagen, como hace ffmpeg. Borra cada trozo al terminar con él, para no ocupar el doble de espacio.
 */
object Joiner {
    /** rate: fotogramas por segundo. limit: cuántos fotogramas escribir como mucho. */
    fun join(format: String, pieces: List<Piece>, output: File, rate: Double, loop: Boolean, limit: Int) {
        if (pieces.isEmpty()) throw IOException("no hay nada que unir")
        DataOutputStream(output.outputStream().buffered(BUFFER)).use { out ->
            if (format == "gif") gif(pieces, out, rate, loop, limit) else png(pieces, out, rate, loop, limit)
        }
    }

    private fun open(piece: Piece) = DataInputStream(piece.file.inputStream().buffered(BUFFER))

    private fun finish(piece: Piece, found: Int, complete: Boolean) {
        if (complete && found != piece.frames) throw IOException("${piece.file.name}: $found fotogramas en vez de ${piece.frames}")
        piece.file.delete()
    }

    // --- GIF ---

    private fun gif(pieces: List<Piece>, out: DataOutputStream, rate: Double, loop: Boolean, limit: Int) {
        var written = 0
        pieces.forEachIndexed { index, piece ->
            if (written == limit) return@forEachIndexed finish(piece, 0, false)
            var found = 0
            open(piece).use { input ->
                val header = ByteArray(13).also(input::readFully)
                if (String(header, 0, 3, Charsets.US_ASCII) != "GIF") throw IOException("${piece.file.name}: no es un GIF")
                val flags = header[10].toInt()
                val palette = palette(input, flags)
                if (index == 0) {
                    out.write(header)
                    out.write(palette)
                    if (loop) {
                        out.write(byteArrayOf(0x21, 0xFF.toByte(), 11))
                        out.write("NETSCAPE2.0".toByteArray())
                        out.write(byteArrayOf(3, 1, 0, 0, 0))
                    }
                }
                var control = ByteArray(4)
                while (written < limit) when (val block = input.readUnsignedByte()) {
                    0x3B -> break
                    0x21 -> if (input.readUnsignedByte() == 0xF9) {
                        input.readUnsignedByte()
                        control = ByteArray(4).also(input::readFully)
                        input.readUnsignedByte()
                    } else copyBlocks(input, null)
                    0x2C -> {
                        // GIF mide el tiempo en centésimas: se reparte el redondeo para que la duración total sea la pedida
                        val delay = (centis(written + 1, rate) - centis(written, rate)).toInt()
                        control[1] = delay.toByte()
                        control[2] = (delay shr 8).toByte()
                        out.write(byteArrayOf(0x21, 0xF9.toByte(), 4))
                        out.write(control)
                        out.write(0)
                        val image = ByteArray(9).also(input::readFully)
                        val own = palette(input, image[8].toInt())
                        // la paleta general del archivo es la del primer trozo: los demás llevan la suya en el fotograma
                        val local = if (own.isEmpty() && index > 0) palette else own
                        if (own.isEmpty() && local.isNotEmpty()) {
                            image[8] = ((image[8].toInt() and 0x78) or 0x80 or (flags and 7)).toByte()
                        }
                        out.write(0x2C)
                        out.write(image)
                        out.write(local)
                        out.write(input.readUnsignedByte())
                        copyBlocks(input, out)
                        control = ByteArray(4)
                        found++
                        written++
                    }
                    else -> throw IOException("${piece.file.name}: bloque $block desconocido")
                }
            }
            finish(piece, found, written < limit)
        }
        out.write(0x3B)
    }

    private fun centis(frame: Int, rate: Double) = Math.round(frame * 100 / rate)

    private fun palette(input: DataInputStream, flags: Int): ByteArray =
        if (flags and 0x80 == 0) ByteArray(0) else ByteArray(3 shl ((flags and 7) + 1)).also(input::readFully)

    private fun copyBlocks(input: DataInputStream, out: DataOutputStream?) {
        val data = ByteArray(255)
        while (true) {
            val size = input.readUnsignedByte()
            input.readFully(data, 0, size)
            out?.write(size)
            out?.write(data, 0, size)
            if (size == 0) return
        }
    }

    // --- PNG animado ---

    private fun png(pieces: List<Piece>, out: DataOutputStream, rate: Double, loop: Boolean, limit: Int) {
        val total = pieces.sumOf { it.frames }.coerceAtMost(limit)
        // la duración de cada fotograma es una fracción con dos números de 16 bits
        val scale = (65535 / rate).toInt().coerceIn(1, 1000)
        val rateScaled = Math.round(rate * scale).toInt().coerceIn(1, 65535)
        var written = 0
        var sequence = 0
        pieces.forEachIndexed { index, piece ->
            if (written == limit) return@forEachIndexed finish(piece, 0, false)
            var found = 0
            open(piece).use { input ->
                val signature = ByteArray(8).also(input::readFully)
                if (!signature.contentEquals(PNG)) throw IOException("${piece.file.name}: no es un PNG")
                var header = ByteArray(0)
                var controlled = false

                fun frame(control: ByteArray): Boolean {
                    if (written == limit) return false
                    chunk(out, "fcTL", bytes {
                        writeInt(sequence++)
                        write(control, 4, 16)
                        writeShort(scale)
                        writeShort(rateScaled)
                        write(control, 24, 2)
                    })
                    controlled = true
                    found++
                    written++
                    return true
                }

                while (true) {
                    val size = input.readInt()
                    val type = ByteArray(4).also(input::readFully).toString(Charsets.US_ASCII)
                    if (size < 0 || size > piece.file.length()) throw EOFException(piece.file.name)
                    val data = ByteArray(size).also(input::readFully)
                    input.readInt()
                    when (type) {
                        "IHDR" -> {
                            header = data
                            if (index == 0) {
                                out.write(PNG)
                                chunk(out, type, data)
                                chunk(out, "acTL", bytes { writeInt(total); writeInt(if (loop) 0 else 1) })
                            }
                        }
                        "fcTL" -> if (!frame(data)) break
                        "IDAT" -> {
                            // con un solo fotograma, ffmpeg escribe un PNG normal
                            if (!controlled) frame(ByteArray(26).also { header.copyInto(it, 4, 0, 8) })
                            if (index == 0) chunk(out, type, data)
                            else chunk(out, "fdAT", bytes { writeInt(sequence++); write(data) })
                        }
                        "fdAT" -> chunk(out, type, bytes { writeInt(sequence++); write(data, 4, size - 4) })
                        "IEND" -> break
                    }
                }
            }
            finish(piece, found, written < limit)
        }
        if (written != total) throw IOException("$written fotogramas en vez de $total")
        chunk(out, "IEND", ByteArray(0))
    }

    private fun bytes(write: DataOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()

    private fun chunk(out: DataOutputStream, type: String, data: ByteArray) {
        val name = type.toByteArray(Charsets.US_ASCII)
        out.writeInt(data.size)
        out.write(name)
        out.write(data)
        out.writeInt(CRC32().apply { update(name); update(data) }.value.toInt())
    }

    private val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private const val BUFFER = 1 shl 16
}
