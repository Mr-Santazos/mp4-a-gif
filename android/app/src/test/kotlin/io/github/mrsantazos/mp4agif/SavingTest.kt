package io.github.mrsantazos.mp4agif

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class SavingTest {
    private fun box(type: String, content: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + content.size).putInt(8 + content.size).put(type.toByteArray()).put(content).array()

    private fun <T> withFile(bytes: ByteArray, use: (File) -> T): T {
        val file = File.createTempFile("fecha", ".mp4")
        try {
            file.writeBytes(bytes)
            return use(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun changesOnlyTheDate() {
        for (version in 0..1) {
            val header = ByteArray(100) { 7 }.also { it[0] = version.toByte() }
            val before = box("ftyp", ByteArray(8)) + box("mdat", ByteArray(50) { 9 })
            withFile(before + box("moov", box("mvhd", header))) { file ->
                assertTrue(Mp4Date.set(file, 0))
                val expected = header.copyOf()
                val date = if (version == 1) ByteBuffer.allocate(16).putLong(2082844800).putLong(2082844800)
                else ByteBuffer.allocate(8).putInt(2082844800).putInt(2082844800)
                date.array().copyInto(expected, 4)
                assertArrayEquals(before + box("moov", box("mvhd", expected)), file.readBytes())
            }
        }
    }

    @Test
    fun leavesOtherFilesAlone() {
        val truncated = box("moov", box("mvhd", ByteArray(100))).copyOf(60)
        for (bytes in listOf("GIF89a, y más datos".toByteArray(), ByteArray(0), ByteArray(40), truncated)) {
            withFile(bytes) { file ->
                assertFalse(Mp4Date.set(file, 0))
                assertArrayEquals(bytes, file.readBytes())
            }
        }
    }

    @Test
    fun namesSeveralOriginals() {
        assertEquals(listOf("Mi web 1", "Otro", "Mi web 2"), Extractor.names(listOf("Mi web", "Otro", "Mi web")))
        assertEquals(listOf("a b c", "video"), Extractor.names(listOf(" a/b: c\n", "??")))
        assertEquals(listOf("😀".repeat(80)), Extractor.names(listOf("😀".repeat(90))))
    }

    @Test
    fun shortensLongNames() {
        assertEquals("Vídeo 1.5 😀.mp4", Gallery.shortName("Vídeo 1.5 😀.mp4"))
        assertEquals("😀".repeat(45) + ".gif", Gallery.shortName("😀".repeat(80) + ".gif"))
    }
}
