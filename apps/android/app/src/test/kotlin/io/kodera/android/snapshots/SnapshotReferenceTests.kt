package io.kodera.android.snapshots

import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import javax.imageio.ImageIO
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Categories
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SnapshotReferenceTests {
    @Test fun newSuiteInheritsReleaseExclusion() {
        val filter = Categories.CategoryFilter.exclude(DebugManifestTest::class.java)
        assertFalse(filter.shouldRun(Description.createTestDescription(NewSnapshotSuite::class.java, "snapshot")))
        assertTrue(filter.shouldRun(Description.createTestDescription(SnapshotReferenceTests::class.java, "helper")))
    }

    private class NewSnapshotSuite : DebugComposeTest()

    @Test fun disabledComparisonFailsBeforeCapturing() {
        val failure = assertThrows(IllegalStateException::class.java) {
            SnapshotReference.capture("p0-testinfra-android-monogram-dark", RoborazziOptions(taskType = RoborazziTaskType.None)) { _, _ ->
                error("Disabled comparison must not capture")
            }
        }
        assertTrue(failure.message.orEmpty().contains("Snapshot comparison is disabled"))
    }

    @Test fun largeReferenceDiffersFromDefault() {
        val default = File("src/test/snapshots/p0-testinfra-android-monogram-dark.png").readBytes()
        val large = File("src/test/snapshots/p0-testinfra-android-monogram-large.png").readBytes()
        assertFalse("Large text must change the witness pixels", default.contentEquals(large))
        val defaultImage = ImageIO.read(ByteArrayInputStream(default))
        val largeImage = ImageIO.read(ByteArrayInputStream(large))
        // The font-scaled tile metric expands the canvas in the large witness.
        assertTrue(largeImage.width > defaultImage.width)
        assertTrue(largeImage.height > defaultImage.height)
    }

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
