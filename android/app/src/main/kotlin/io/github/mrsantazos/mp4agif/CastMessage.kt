package io.github.mrsantazos.mp4agif

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException

/**
 * Un mensaje del protocolo de Google Cast: un protobuf con seis campos, precedido de su tamaño en cuatro bytes.
 * Está escrito a mano para no depender de Google Play Services, que no es software libre.
 */
data class CastMessage(val source: String, val destination: String, val namespace: String, val payload: String) {
    fun encode(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(0x08, 0)) // protocol_version = CASTV2_1_0
        body.text(2, source)
        body.text(3, destination)
        body.text(4, namespace)
        body.write(byteArrayOf(0x28, 0)) // payload_type = STRING
        body.text(6, payload)
        val size = body.size()
        return byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(), (size shr 8).toByte(), size.toByte()) + body.toByteArray()
    }

    companion object {
        private const val MAX = 1 shl 20

        private fun ByteArrayOutputStream.text(field: Int, value: String) {
            val bytes = value.toByteArray()
            write(field shl 3 or 2)
            var size = bytes.size
            while (size > 0x7f) {
                write(size and 0x7f or 0x80)
                size = size ushr 7
            }
            write(size)
            write(bytes)
        }

        /** Lee el siguiente mensaje. Lanza [EOFException] si se ha cerrado la conexión. */
        fun read(input: DataInputStream): CastMessage {
            val size = input.readInt()
            if (size !in 0..MAX) throw IOException("mensaje de $size bytes")
            return decode(ByteArray(size).also(input::readFully))
        }

        fun decode(bytes: ByteArray): CastMessage {
            val texts = HashMap<Int, String>()
            var at = 0
            fun number(): Int {
                var value = 0L
                var shift = 0
                while (true) {
                    if (at >= bytes.size || shift > 63) throw IOException("mensaje cortado")
                    val byte = bytes[at++].toInt()
                    value = value or ((byte and 0x7f).toLong() shl shift)
                    if (byte and 0x80 == 0) return value.toInt()
                    shift += 7
                }
            }
            while (at < bytes.size) {
                val key = number()
                when (key and 7) {
                    0 -> number()
                    1 -> at += 8
                    2 -> {
                        val size = number()
                        if (size < 0 || size > bytes.size - at) throw IOException("mensaje cortado")
                        texts[key ushr 3] = String(bytes, at, size)
                        at += size
                    }
                    5 -> at += 4
                    else -> throw IOException("campo desconocido")
                }
            }
            return CastMessage(texts[2].orEmpty(), texts[3].orEmpty(), texts[4].orEmpty(), texts[6].orEmpty())
        }
    }
}
