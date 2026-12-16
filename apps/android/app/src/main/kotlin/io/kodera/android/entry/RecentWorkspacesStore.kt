package io.kodera.android.entry

import android.content.Context

data class RecentWorkspace(val slug: String, val displayName: String)

/** Local display hints only. Every use still needs fresh Core discovery. */
class RecentWorkspacesStore(private val storage: Storage) {
    interface Storage {
        fun contains(): Boolean
        fun read(): String?
        fun write(payload: String)
        fun clear()
    }

    constructor(context: Context) : this(object : Storage {
        private val preferences = context.applicationContext.getSharedPreferences("kodera_recent_workspaces_v1", Context.MODE_PRIVATE)
        override fun contains() = preferences.contains("workspaces")
        override fun read(): String? = preferences.getString("workspaces", null)
        override fun write(payload: String) { preferences.edit().putString("workspaces", payload).apply() }
        override fun clear() { preferences.edit().remove("workspaces").apply() }
    })

    fun load(): List<RecentWorkspace> {
        if (!storage.contains()) return emptyList()
        val raw = try { storage.read() } catch (_: Exception) { return corrupt() }
        if (raw == null || raw.length > MAX_PAYLOAD) return corrupt()
        // A bounded, versioned two-column format. Sanitized names cannot contain its delimiters.
        val lines = raw.split('\n')
        if (lines.first() != "v1" || lines.drop(1).any { it.count { c -> c == '\t' } != 1 }) return corrupt()
        val clean = lines.drop(1).mapNotNull { line ->
            val slug = line.substringBefore('\t')
            if (!OrganisationEntryViewModel.isCanonicalSlug(slug)) null
            else RecentWorkspace(slug, sanitizeDisplayName(line.substringAfter('\t'), slug))
        }.distinctBy { it.slug }.take(MAX_ENTRIES)
        if (clean.isEmpty()) return corrupt()
        val serialized = serialize(clean)
        if (serialized != raw) storage.write(serialized)
        return clean
    }

    fun record(slug: String, displayName: String): List<RecentWorkspace> {
        val existing = load()
        if (!OrganisationEntryViewModel.isCanonicalSlug(slug)) return existing
        val recent = RecentWorkspace(slug, sanitizeDisplayName(displayName, slug))
        val updated = (listOf(recent) + existing.filterNot { it.slug == slug }).take(MAX_ENTRIES)
        if (updated != existing) storage.write(serialize(updated))
        return updated
    }

    fun clear() { if (storage.contains()) storage.clear() }

    private fun corrupt(): List<RecentWorkspace> { clear(); return emptyList() }
    private fun serialize(entries: List<RecentWorkspace>): String =
        (listOf("v1") + entries.map { "${it.slug}\t${it.displayName}" }).joinToString("\n")

    companion object {
        private const val MAX_ENTRIES = 5
        private const val MAX_PAYLOAD = 4096

        fun sanitizeDisplayName(raw: String, fallbackSlug: String): String {
            val clean = StringBuilder()
            var spacePending = false
            val points = raw.codePoints().iterator()
            while (points.hasNext()) {
                val point = points.nextInt()
                when (Character.getType(point)) {
                    Character.CONTROL.toInt(), Character.FORMAT.toInt(),
                    Character.SURROGATE.toInt(),
                    Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> continue
                }
                if (Character.isWhitespace(point) || Character.isSpaceChar(point)) {
                    spacePending = clean.isNotEmpty()
                    continue
                }
                val needed = Character.charCount(point) + if (spacePending) 1 else 0
                if (clean.length + needed > 80) break
                if (spacePending) clean.append(' ')
                clean.appendCodePoint(point)
                spacePending = false
            }
            return clean.toString().ifEmpty { fallbackSlug }
        }
    }
}
