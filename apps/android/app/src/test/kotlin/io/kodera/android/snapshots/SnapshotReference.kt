package io.kodera.android.snapshots

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/** Recording is explicit and local; verification never creates a missing baseline. */
internal object SnapshotReference {
    private val forbidden = setOf("tEXt", "iTXt", "zTXt", "eXIf", "caBX", "dSIG")

    fun capture(name: String, captureImage: (File) -> Unit) {
        val reference = File("src/test/snapshots/$name.png")
        val recording = System.getProperty("roborazzi.test.record") == "true"
        if (!recording) {
            check(reference.isFile) { "Missing snapshot $reference; record it locally with recordRoborazziDebug" }
            captureImage(reference.absoluteFile)
            return
        }
        check(System.getenv("CI").isNullOrEmpty() || System.getenv("CI") == "false") {
            "Snapshot recording is local only"
        }
        val temporary = File.createTempFile("snapshot-", ".png", File("build").apply { mkdirs() })
        try {
            captureImage(temporary.absoluteFile)
            reference.parentFile?.mkdirs()
            reference.writeBytes(withoutMetadata(temporary.readBytes()))
        } finally {
            temporary.delete()
        }
    }

    internal fun withoutMetadata(raw: ByteArray): ByteArray {
        require(raw.take(8) == listOf(137, 80, 78, 71, 13, 10, 26, 10).map { it.toByte() })
        val result = ByteArrayOutputStream().apply { write(raw, 0, 8) }
        var offset = 8
        while (offset < raw.size) {
            require(offset + 12 <= raw.size)
            val length = ByteBuffer.wrap(raw, offset, 4).int
            require(length >= 0 && length <= raw.size - offset - 12)
            val kind = String(raw, offset + 4, 4, Charsets.US_ASCII)
            if (kind !in forbidden) result.write(raw, offset, length + 12)
            offset += length + 12
            if (kind == "IEND") {
                require(offset == raw.size)
                return result.toByteArray()
            }
        }
        error("Missing PNG end")
    }
}
