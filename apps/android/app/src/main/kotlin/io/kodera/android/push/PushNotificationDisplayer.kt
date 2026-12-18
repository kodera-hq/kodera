package io.kodera.android.push

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.kodera.android.MainActivity
import io.kodera.android.R
import io.kodera.android.client.Dec3WakeupPayload
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe tracker of the currently foreground-visible conversation `(canonicalIssuer, orgId, channelId, roomId)`
 * used for DEC-3 foreground notification suppression.
 */
class ForegroundConversationTracker {
    data class ActiveTarget(
        val isForeground: Boolean = false,
        val canonicalIssuer: String? = null,
        val organisationId: String? = null,
        val channelId: String? = null,
        val roomId: String? = null,
    )

    private val current = AtomicReference(ActiveTarget())

    fun snapshot(): ActiveTarget = current.get()

    fun setForeground(foreground: Boolean) {
        current.updateAndGet { prev ->
            if (!foreground) prev.copy(isForeground = false) else prev.copy(isForeground = true)
        }
    }

    fun setActiveConversation(
        organisationId: String?,
        channelId: String?,
        roomId: String? = null,
        canonicalIssuer: String? = null,
    ) {
        current.updateAndGet { prev ->
            prev.copy(
                canonicalIssuer = canonicalIssuer,
                organisationId = organisationId,
                channelId = channelId,
                roomId = roomId,
            )
        }
    }

    fun clear() {
        current.set(ActiveTarget())
    }

    /**
     * Returns `true` when the app is actively in the foreground AND the user is already viewing
     * the exact matching `(canonicalIssuer, organisationId, channelId/roomId)`.
     */
    fun isViewing(
        organisationId: String?,
        channelId: String?,
        roomId: String?,
        canonicalIssuer: String? = null,
    ): Boolean {
        val state = current.get()
        if (!state.isForeground) return false
        if (state.organisationId == null) return false
        if (canonicalIssuer != null && state.canonicalIssuer != null && state.canonicalIssuer != canonicalIssuer) {
            return false
        }
        if (organisationId != null && state.organisationId != organisationId) return false
        if (roomId != null && state.roomId != null && state.roomId == roomId) return true
        if (channelId != null && state.channelId != null && state.channelId == channelId) return true
        return false
    }
}

/**
 * DEC-3 fail-closed local notification renderer for Android.
 *
 * Security & privacy invariants:
 * - Dedicated messaging channel (`kodera_messages`, `IMPORTANCE_DEFAULT`, `VISIBILITY_PRIVATE`).
 * - Suppresses OS notifications when the user is already viewing the target `(orgId, channelId/roomId)` in foreground.
 * - Confidential/encrypted OR unknown/unmapped rooms ALWAYS render generic localized copy
 *   (`R.string.push_new_confidential_message` / `R.string.push_new_message`) with ZERO vault/FFI
 *   access and ZERO cleartext message/sender/channel leak.
 * - Tap routing uses an explicit, HMAC-SHA256-authenticated `PendingIntent.getActivity` targeting
 *   `MainActivity` with custom action [PushTapTarget.ACTION_OPEN_PUSH_TARGET], per-room intent
 *   identifier disambiguation, and `FLAG_IMMUTABLE or FLAG_UPDATE_CURRENT`.
 */
class PushNotificationDisplayer(
    private val context: Context,
    private val foregroundTracker: ForegroundConversationTracker,
    private val notificationManager: NotificationManager? = context.getSystemService(NotificationManager::class.java),
    private val tapHmacKeyProvider: () -> ByteArray? = { null },
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val hasPostPermission: () -> Boolean = {
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    },
) {
    /** Creates or refreshes the localized messaging notification channel (`VISIBILITY_PRIVATE`). */
    fun ensureChannel() {
        val nm = notificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID_MESSAGES,
            context.getString(R.string.push_channel_messages_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.push_channel_messages_description)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(true)
        }
        nm.createNotificationChannel(channel)
    }

    /**
     * Evaluates foreground suppression, permission state, and DEC-3 fail-closed copy, then posts
     * a local notification when appropriate. Returns `true` if a notification was posted.
     */
    fun displayWakeup(
        wakeup: Dec3WakeupPayload,
        roomHint: PushRoomRouteHint? = null,
    ): Boolean {
        if (!wakeup.shouldNotifyUser) return false
        val roomId = wakeup.roomId
        val organisationId = roomHint?.organisationId
        val canonicalIssuer = roomHint?.canonicalIssuer
        val channelId = roomHint?.channelId

        // Foreground suppression for matching active (canonicalIssuer, orgId, channelId/roomId).
        if (foregroundTracker.isViewing(organisationId, channelId, roomId, canonicalIssuer)) {
            return false
        }
        if (sdkIntProvider() >= 33 && !hasPostPermission()) {
            return false
        }
        val nm = notificationManager ?: return false
        ensureChannel()

        // Fail-closed generic copy: zero vault/FFI access, zero cleartext leak.
        val bodyRes = if (roomHint?.isConfidential == true) {
            R.string.push_new_confidential_message
        } else {
            R.string.push_new_message
        }
        val title = context.getString(R.string.brand_name)
        val body = context.getString(bodyRes)

        val hmacKey = runCatching { tapHmacKeyProvider() }.getOrNull()
        val contentIntent = if (roomId != null && hmacKey != null && hmacKey.size == PushTapTarget.HMAC_KEY_BYTES) {
            val tapTarget = runCatching {
                PushTapTarget(
                    roomId = validRoomOrNull(roomId) ?: return@runCatching null,
                    eventId = wakeup.eventId,
                    canonicalIssuer = canonicalIssuer,
                    organisationId = organisationId,
                    channelId = channelId,
                )
            }.getOrNull()
            tapTarget?.let { target ->
                val intent = target.toActivityIntent(context, MainActivity::class.java, hmacKey)
                PendingIntent.getActivity(
                    context,
                    requestCodeForRoom(canonicalIssuer, organisationId, roomId),
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
        } else {
            null
        }

        val notification = Notification.Builder(context, CHANNEL_ID_MESSAGES)
            .setSmallIcon(R.drawable.kodera_monogram)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .apply {
                if (contentIntent != null) setContentIntent(contentIntent)
                val unread = wakeup.unreadCount
                if (unread != null && unread > 0) setNumber(unread)
            }
            .build()

        val tag = roomId ?: wakeup.eventId ?: DEFAULT_TAG
        nm.notify(NOTIFICATION_TAG_PREFIX + tag, notificationIdFor(roomId, wakeup.eventId), notification)
        return true
    }

    /** Cancels all posted Kodera messaging notifications (used on sign-out and account deletion). */
    fun cancelAll() {
        val nm = notificationManager ?: return
        runCatching {
            for (active in nm.activeNotifications) {
                if (active.tag?.startsWith(NOTIFICATION_TAG_PREFIX) == true) {
                    nm.cancel(active.tag, active.id)
                }
            }
        }
    }

    private fun validRoomOrNull(roomId: String): String? =
        roomId.takeIf { io.kodera.android.client.Dec3PushWakeupParser.validRoomId(it) }

    companion object {
        const val CHANNEL_ID_MESSAGES: String = "kodera_messages"
        const val NOTIFICATION_TAG_PREFIX: String = "kodera.msg:"
        private const val DEFAULT_TAG: String = "wakeup"

        fun notificationIdFor(roomId: String?, eventId: String?): Int =
            stablePositiveInt("notif|${roomId ?: eventId ?: DEFAULT_TAG}")

        fun requestCodeForRoom(canonicalIssuer: String?, organisationId: String?, roomId: String): Int =
            stablePositiveInt("tap|${canonicalIssuer.orEmpty()}|${organisationId.orEmpty()}|$roomId")

        private fun stablePositiveInt(input: String): Int {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val raw = ((digest[0].toInt() and 0x7F) shl 24) or
                ((digest[1].toInt() and 0xFF) shl 16) or
                ((digest[2].toInt() and 0xFF) shl 8) or
                (digest[3].toInt() and 0xFF)
            return raw
        }
    }
}
