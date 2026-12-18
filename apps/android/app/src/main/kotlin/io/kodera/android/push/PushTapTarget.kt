package io.kodera.android.push

import android.content.Context
import android.content.Intent
import io.kodera.android.client.Dec3PushWakeupParser
import io.kodera.android.domain.TrustPolicy

/**
 * Validated notification tap target delivered via explicit intent to `MainActivity`.
 *
 * Uses a custom internal action ([ACTION_OPEN_PUSH_TARGET]) and explicit component targeting —
 * never an implicit browsable intent — with strict fail-closed validation of every extra.
 */
data class PushTapTarget(
    val roomId: String,
    val eventId: String? = null,
    val organisationId: String? = null,
    val channelId: String? = null,
) {
    init {
        require(Dec3PushWakeupParser.validRoomId(roomId)) { "invalid roomId" }
        require(eventId == null || Dec3PushWakeupParser.validEventId(eventId)) { "invalid eventId" }
        require(organisationId == null || TrustPolicy.canonicalNonNilUUID(organisationId)) { "invalid organisationId" }
        require(channelId == null || TrustPolicy.canonicalNonNilUUID(channelId)) { "invalid channelId" }
    }

    /** Builds an explicit Activity intent targeting [activityClass] inside this application package. */
    fun toActivityIntent(context: Context, activityClass: Class<*>): Intent =
        Intent(context, activityClass).apply {
            action = ACTION_OPEN_PUSH_TARGET
            setPackage(context.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_ROOM_ID, roomId)
            if (eventId != null) putExtra(EXTRA_EVENT_ID, eventId)
            if (organisationId != null) putExtra(EXTRA_ORGANISATION_ID, organisationId)
            if (channelId != null) putExtra(EXTRA_CHANNEL_ID, channelId)
        }

    companion object {
        const val ACTION_OPEN_PUSH_TARGET: String = "io.kodera.android.action.OPEN_PUSH_TARGET"
        const val EXTRA_ROOM_ID: String = "io.kodera.android.extra.PUSH_ROOM_ID"
        const val EXTRA_EVENT_ID: String = "io.kodera.android.extra.PUSH_EVENT_ID"
        const val EXTRA_ORGANISATION_ID: String = "io.kodera.android.extra.PUSH_ORGANISATION_ID"
        const val EXTRA_CHANNEL_ID: String = "io.kodera.android.extra.PUSH_CHANNEL_ID"

        /**
         * Parses and strictly validates an incoming push tap [intent].
         * Returns `null` on wrong action, recents replay (`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`),
         * missing/invalid `room_id`, or any malformed optional extra.
         */
        fun fromIntent(intent: Intent?): PushTapTarget? {
            if (intent == null || intent.action != ACTION_OPEN_PUSH_TARGET) return null
            if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
            val roomId = intent.getStringExtra(EXTRA_ROOM_ID)
            if (!Dec3PushWakeupParser.validRoomId(roomId)) return null
            val rawEventId = intent.getStringExtra(EXTRA_EVENT_ID)
            if (rawEventId != null && !Dec3PushWakeupParser.validEventId(rawEventId)) return null
            val rawOrgId = intent.getStringExtra(EXTRA_ORGANISATION_ID)
            if (rawOrgId != null && !TrustPolicy.canonicalNonNilUUID(rawOrgId)) return null
            val rawChannelId = intent.getStringExtra(EXTRA_CHANNEL_ID)
            if (rawChannelId != null && !TrustPolicy.canonicalNonNilUUID(rawChannelId)) return null
            return PushTapTarget(
                roomId = checkNotNull(roomId),
                eventId = rawEventId,
                organisationId = rawOrgId,
                channelId = rawChannelId,
            )
        }
    }
}
