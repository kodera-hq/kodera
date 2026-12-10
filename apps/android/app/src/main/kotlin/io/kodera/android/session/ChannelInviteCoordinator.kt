package io.kodera.android.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.domain.MatrixInvitationError
import io.kodera.android.domain.MatrixInvitationFailure
import io.kodera.android.domain.MatrixRoomAlias
import io.kodera.android.domain.MatrixRoomId
import io.kodera.android.domain.MatrixServerName
import io.kodera.android.domain.MatrixUserId
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.domain.UniversalMatrixInvitation

enum class ChannelInviteError {
    INVALID_SCOPE,
    STALE_CONTEXT,
    STOPPED,
    INVALID_RECIPIENT,
    TRANSPORT_FAILED,
}

class ChannelInviteFailure(
    val reason: ChannelInviteError,
    val recipientError: MatrixInvitationError? = null,
) : Exception(reason.name)

enum class ChannelInviteShareFormat {
    MATRIX_TO_URL,
    MATRIX_URI,
    CANONICAL_ALIAS,
}

sealed interface ChannelInviteStatus {
    data object Idle : ChannelInviteStatus
    data class Sent(val recipient: MatrixUserId) : ChannelInviteStatus
    data class Unprovisioned(val recipient: MatrixUserId) : ChannelInviteStatus
    data class Failed(val error: ChannelInviteError) : ChannelInviteStatus
}

fun interface MatrixRoomInviteTransport {
    fun sendRoomInvite(
        organisationId: String,
        roomIdentifier: String,
        recipient: MatrixUserId,
    )
}

/** Scoped channel metadata constructing canonical Matrix invitation URIs without any literal URL in `:app`. */
@ConsistentCopyVisibility
data class ChannelInviteScope private constructor(
    val organisationId: String,
    val channelId: String,
    val channelName: String,
    val serverName: MatrixServerName,
    val canonicalAlias: MatrixRoomAlias?,
    val roomId: MatrixRoomId?,
    val invitation: UniversalMatrixInvitation,
) {
    val hasProvisionedRoomTarget: Boolean
        get() = canonicalAlias != null || roomId != null

    val roomTargetIdentifier: String?
        get() = roomId?.rawValue ?: canonicalAlias?.rawValue

    companion object {
        fun create(
            organisationId: String,
            channelId: String,
            channelName: String,
            serverName: MatrixServerName,
            canonicalAlias: MatrixRoomAlias? = null,
            roomId: MatrixRoomId? = null,
        ): ChannelInviteScope {
            if (!TrustPolicy.canonicalNonNilUUID(organisationId) ||
                !isBoundedLabel(channelId) ||
                !isBoundedLabel(channelName)
            ) {
                throw ChannelInviteFailure(ChannelInviteError.INVALID_SCOPE)
            }
            val invitation = try {
                when {
                    roomId != null -> UniversalMatrixInvitation.forRoom(
                        roomId = roomId,
                        canonicalAlias = canonicalAlias,
                        channelSlug = channelName,
                        serverName = serverName,
                    )
                    canonicalAlias != null -> UniversalMatrixInvitation.forRoomAlias(
                        alias = canonicalAlias,
                        via = listOf(serverName),
                    )
                    else -> UniversalMatrixInvitation.forRoomAlias(
                        alias = MatrixRoomAlias.suggested(channelName, serverName),
                        via = listOf(serverName),
                    )
                }
            } catch (_: MatrixInvitationFailure) {
                throw ChannelInviteFailure(ChannelInviteError.INVALID_SCOPE)
            }
            return ChannelInviteScope(
                organisationId = organisationId,
                channelId = channelId,
                channelName = channelName,
                serverName = serverName,
                canonicalAlias = canonicalAlias,
                roomId = roomId,
                invitation = invitation,
            )
        }

        private fun isBoundedLabel(value: String): Boolean {
            if (value.isBlank() || value != value.trim()) return false
            val utf8 = value.toByteArray(Charsets.UTF_8)
            if (utf8.size !in 1..256 || String(utf8, Charsets.UTF_8) != value) return false
            return value.none { Character.isISOControl(it) }
        }
    }
}

/** Opaque operation fence preventing stale invite sheets from mutating newer scopes. */
class ChannelInviteContext internal constructor(
    private val owner: Any,
    private val generation: Long,
    val scope: ChannelInviteScope,
) {
    internal fun matches(expectedOwner: Any, expectedGeneration: Long, expectedScope: ChannelInviteScope?): Boolean =
        owner === expectedOwner && generation == expectedGeneration && scope == expectedScope
}

/**
 * Coordinates in-app universal Matrix share links and validated `@localpart:domain` direct invites.
 * Never opens external URLs; reports `Unprovisioned` honestly when live Matrix room transport is absent.
 */
class ChannelInviteCoordinator(
    private val inviteTransport: MatrixRoomInviteTransport? = null,
) {
    private val owner = Any()
    private var generation: Long = 1L
    private var stopped = false

    var activeScope by mutableStateOf<ChannelInviteScope?>(null)
        private set

    var status by mutableStateOf<ChannelInviteStatus>(ChannelInviteStatus.Idle)
        private set

    var lastCopiedFormat by mutableStateOf<ChannelInviteShareFormat?>(null)
        private set

    @Synchronized
    fun configureOrganisation(organisationId: String?) {
        if (stopped) return
        if (organisationId == null || activeScope?.organisationId != organisationId) {
            activeScope = null
            status = ChannelInviteStatus.Idle
            lastCopiedFormat = null
            generation += 1L
        }
    }

    @Synchronized
    fun openSheet(scope: ChannelInviteScope): ChannelInviteContext {
        if (stopped) throw ChannelInviteFailure(ChannelInviteError.STOPPED)
        generation += 1L
        activeScope = scope
        status = ChannelInviteStatus.Idle
        lastCopiedFormat = null
        return ChannelInviteContext(owner, generation, scope)
    }

    @Synchronized
    fun isCurrentContext(context: ChannelInviteContext?): Boolean =
        !stopped && context != null && activeScope != null && context.matches(owner, generation, activeScope)

    @Synchronized
    fun dismissSheet(context: ChannelInviteContext?) {
        if (stopped) return
        if (context == null || context.matches(owner, generation, activeScope)) {
            activeScope = null
            status = ChannelInviteStatus.Idle
            lastCopiedFormat = null
            generation += 1L
        }
    }

    @Synchronized
    fun shareText(format: ChannelInviteShareFormat, context: ChannelInviteContext): String {
        val current = requireValidContext(context)
        return when (format) {
            ChannelInviteShareFormat.MATRIX_TO_URL -> current.invitation.matrixToUrlString
            ChannelInviteShareFormat.MATRIX_URI -> current.invitation.matrixUriString
            ChannelInviteShareFormat.CANONICAL_ALIAS ->
                current.invitation.displayAlias ?: current.invitation.canonicalIdentifier
        }
    }

    @Synchronized
    fun copyInvitation(
        format: ChannelInviteShareFormat,
        context: ChannelInviteContext,
        copySink: (String) -> Unit,
    ): String {
        val value = shareText(format, context)
        copySink(value)
        lastCopiedFormat = format
        return value
    }

    @Synchronized
    fun sendDirectInvite(
        rawMatrixUserId: String,
        context: ChannelInviteContext,
    ): ChannelInviteStatus {
        val current = requireValidContext(context)
        val trimmed = rawMatrixUserId.trim()
        val recipient = try {
            MatrixUserId.parse(trimmed)
        } catch (failure: MatrixInvitationFailure) {
            status = ChannelInviteStatus.Failed(ChannelInviteError.INVALID_RECIPIENT)
            throw ChannelInviteFailure(ChannelInviteError.INVALID_RECIPIENT, failure.reason)
        }

        val roomTarget = current.roomTargetIdentifier
        val transport = inviteTransport
        if (roomTarget == null || transport == null) {
            status = ChannelInviteStatus.Unprovisioned(recipient)
            return status
        }

        try {
            transport.sendRoomInvite(current.organisationId, roomTarget, recipient)
            status = ChannelInviteStatus.Sent(recipient)
            return status
        } catch (_: Throwable) {
            status = ChannelInviteStatus.Failed(ChannelInviteError.TRANSPORT_FAILED)
            throw ChannelInviteFailure(ChannelInviteError.TRANSPORT_FAILED)
        }
    }

    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        activeScope = null
        status = ChannelInviteStatus.Idle
        lastCopiedFormat = null
        generation += 1L
    }

    private fun requireValidContext(context: ChannelInviteContext): ChannelInviteScope {
        if (stopped) throw ChannelInviteFailure(ChannelInviteError.STOPPED)
        val current = activeScope ?: throw ChannelInviteFailure(ChannelInviteError.STALE_CONTEXT)
        if (!context.matches(owner, generation, current)) {
            throw ChannelInviteFailure(ChannelInviteError.STALE_CONTEXT)
        }
        return current
    }
}
