package io.kodera.android.snapshots

import com.github.takahirom.roborazzi.RoborazziOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files

/** Recording is explicit and local; verification never creates a missing baseline. */
internal object SnapshotReference {
    private val forbidden = setOf("tEXt", "iTXt", "zTXt", "eXIf", "caBX", "dSIG")

    fun capture(
        name: String,
        options: RoborazziOptions = RoborazziOptions(),
        captureImage: (File, RoborazziOptions) -> Unit,
    ) {
        val reference = File("src/test/snapshots/$name.png")
        val recording = options.taskType.isRecording()
        val comparing = options.taskType.isComparing() || options.taskType.isVerifying()
        check(recording || comparing) { "Snapshot comparison is disabled; enable roborazzi.test.verify" }
        if (comparing) {
            check(reference.isFile) { "Missing snapshot $reference; record it locally with recordRoborazziDebug" }
        }
        if (!recording) {
            captureImage(reference.absoluteFile, options)
            return
        }
        check(System.getenv("CI").isNullOrEmpty() || System.getenv("CI") == "false") {
            "Snapshot recording is local only"
        }
        val temporaryDirectory = Files.createTempDirectory(File("build").apply { mkdirs() }.toPath(), "snapshot-").toFile()
        val temporary = File(temporaryDirectory, "$name.png")
        try {
            // Mixed compare/record modes need an actual baseline, never an empty PNG.
            if (comparing) reference.copyTo(temporary)
            captureImage(temporary.absoluteFile, options)
            reference.parentFile?.mkdirs()
            reference.writeBytes(withoutMetadata(temporary.readBytes()))
        } finally {
            temporaryDirectory.deleteRecursively()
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
