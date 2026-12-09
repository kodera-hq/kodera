package io.kodera.android.snapshots

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import javax.imageio.ImageIO
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SnapshotReferenceTests {
    @Test fun recordingRemovesEveryForbiddenChunkWithoutChangingPixels() {
        val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).apply { setRGB(0, 0, 0xff123456.toInt()) }
        val original = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        for (kind in listOf("tEXt", "iTXt", "zTXt", "eXIf", "caBX", "dSIG")) {
            val payload = kind.toByteArray(Charsets.US_ASCII) + byteArrayOf(1, 2, 3)
            val chunk = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use {
                    it.writeInt(3)
                    it.write(payload)
                    it.writeInt(CRC32().apply { update(payload) }.value.toInt())
                }
            }.toByteArray()
            val withMetadata = original.copyOfRange(0, 33) + chunk + original.copyOfRange(33, original.size)
            val stripped = SnapshotReference.withoutMetadata(withMetadata)
            assertArrayEquals(kind, original, stripped)
            assertEquals(image.getRGB(0, 0), ImageIO.read(ByteArrayInputStream(stripped)).getRGB(0, 0))
        }
    }
}
