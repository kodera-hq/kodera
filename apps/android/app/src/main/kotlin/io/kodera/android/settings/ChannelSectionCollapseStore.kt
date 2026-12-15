package io.kodera.android.settings

import android.content.Context
import org.json.JSONArray
import org.json.JSONException

/** Stores section IDs per organisation on this device. */
internal class ChannelSectionCollapseStore(private val backing: KeyValueBacking) {
    constructor(context: Context) : this(SharedPreferencesBacking(context))

    fun collapsedSections(organisationId: String): Set<String> {
        val stored = backing.getString(key(organisationId)) ?: return emptySet()
        return try {
            val sections = JSONArray(stored)
            buildSet {
                for (index in 0 until sections.length()) {
                    (sections.get(index) as? String)?.let { add(it) }
                }
            }
        } catch (_: JSONException) {
            emptySet()
        }
    }

    fun toggle(organisationId: String, sectionId: String): Set<String> {
        val collapsed = collapsedSections(organisationId).toMutableSet()
        if (!collapsed.add(sectionId)) collapsed.remove(sectionId)
        backing.putString(key(organisationId), JSONArray(collapsed.sorted()).toString())
        return collapsed
    }

    private fun key(organisationId: String): String = "channels_collapsed_sections.$organisationId"
}
