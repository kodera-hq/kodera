package io.kodera.android.client

import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.TrustPolicy
import okhttp3.Response

enum class WorkspaceState { NOT_INITIALISED, INITIALISED }
enum class WorkspaceSetupState { PENDING, RUNNING, READY, FAILED }
enum class WorkspaceSetupReason { AWAITING_OWNER_CONFIRMATION, ISSUER_UNTRUSTED, REALM_JOB_FAILED }
enum class WorkspaceChannelLifecycle { ACTIVE, ARCHIVED }

data class WorkspaceSetup(val state: WorkspaceSetupState, val reason: WorkspaceSetupReason?)

/** Server-filtered metadata only. A ready room does not establish current Matrix access. */
/** Display precedence is independent of translated names and stored positions. */
fun isArrivalsChannelName(name: String, templateKey: String? = null): Boolean =
    listOf(name, templateKey.orEmpty()).any { value ->
        java.text.Normalizer.normalize(value.trim().removePrefix("#"), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "").lowercase(java.util.Locale.ROOT) in setOf("arrivals", "arrivees")
    }

data class WorkspaceChannel(val id: String, val kind: ChannelKind, val name: String,
    val templateKey: String?, val topic: String, val lifecycle: WorkspaceChannelLifecycle,
    val roomState: ChannelRoomState, val isConfidential: Boolean? = null, val canInvite: Boolean? = null) {
    /** Fail-closed per-channel invite permission computed by Core. */
    val effectiveCanInvite: Boolean get() = canInvite == true
}

data class WorkspaceCategory(val id: String, val name: String, val templateKey: String?,
    val channels: List<WorkspaceChannel>)

/** One caller's ordered view; never messages, room identifiers, occupancy or provider authority. */
data class WorkspaceSnapshot(val organisationId: String, val state: WorkspaceState,
    val setup: WorkspaceSetup, val canInitialise: Boolean, val id: String?,
    val categories: List<WorkspaceCategory>, val uncategorisedChannels: List<WorkspaceChannel>,
    val canInvite: Boolean? = null, val canCreateChannel: Boolean? = null,
    val canManageWorkspace: Boolean? = null,
    val allowMemberChannelCreation: Boolean = false,
    val allowMemberInvites: Boolean = false,
    val allowLinkPreviews: Boolean = false,
    val defaultUiMode: String? = null,
    val defaultChannelId: String? = null,
    val displayName: String? = null,
    val logoUrl: String? = null) {
    /** Fail-closed workspace capability projections computed by Core. */
    val effectiveCanInvite: Boolean get() = canInvite == true
    val effectiveCanCreateChannel: Boolean get() = canCreateChannel == true
    val effectiveCanManageWorkspace: Boolean get() = canManageWorkspace == true
}

sealed interface WorkspaceFailure {
    data object ProtocolViolation : WorkspaceFailure
    data object Forbidden : WorkspaceFailure
    data object NotFound : WorkspaceFailure
    data object ServiceUnavailable : WorkspaceFailure
    data object IdentityUnavailable : WorkspaceFailure
    data class Transport(val reason: TransportFailure) : WorkspaceFailure
}

sealed interface WorkspaceOutcome {
    data class Loaded(val workspace: WorkspaceSnapshot) : WorkspaceOutcome
    data object SignedOut : WorkspaceOutcome
    data class Unavailable(val failure: WorkspaceFailure) : WorkspaceOutcome
}

/**
 * An unconditional, uncached `getWorkspace` read through the signed-in session's [CoreRequester].
 * The caller supplies an organisation from its current membership; Core authorises it again.
 * This client owns no requester, token, cache or provider connection. [fetch] blocks off the main
 * thread. A consumer must fence an already-sent answer against the session before presenting it.
 */
class CoreWorkspaceClient(private val requester: CoreRequester) {
    fun fetch(organisationId: String): WorkspaceOutcome {
        // Refuse before asking for a token, including path/encoding attempts in the identifier.
        if (!TrustPolicy.canonicalNonNilUUID(organisationId)) return unavailable(WorkspaceFailure.ProtocolViolation)
        return when (val reply = requester.get("/api/v1/organisations/$organisationId/workspace") { read(it, organisationId) }) {
            is CoreReply.Answered -> reply.value
            CoreReply.Forbidden -> unavailable(WorkspaceFailure.Forbidden)
            CoreReply.SignedOut -> WorkspaceOutcome.SignedOut
            CoreReply.IdentityUnavailable -> unavailable(WorkspaceFailure.IdentityUnavailable)
            CoreReply.Unsendable, CoreReply.PathRefused -> unavailable(WorkspaceFailure.ProtocolViolation)
            is CoreReply.Transport -> unavailable(WorkspaceFailure.Transport(reply.reason))
        }
    }

    private fun read(response: Response, organisationId: String): WorkspaceOutcome = when (response.code) {
        200 -> {
            val body = CoreRequester.bounded(response.body.byteStream())
            if (body == null) unavailable(WorkspaceFailure.ProtocolViolation)
            else try { WorkspaceOutcome.Loaded(decode(body, organisationId)) }
                catch (_: DiscoveryDecodingException) { unavailable(WorkspaceFailure.ProtocolViolation) }
        }
        404 -> unavailable(WorkspaceFailure.NotFound)
        429, in 500..599 -> unavailable(WorkspaceFailure.ServiceUnavailable)
        // There is no cached view or conditional request: even a bodyless 304 is a protocol failure.
        else -> unavailable(WorkspaceFailure.ProtocolViolation)
    }

    internal companion object {
        private fun unavailable(failure: WorkspaceFailure) = WorkspaceOutcome.Unavailable(failure)

        fun decode(data: ByteArray, organisationId: String): WorkspaceSnapshot {
            val root = StrictJson.parse(data, CoreRequester.BODY_LIMIT).objectValue()
            fields(root.filterKeys {
                it !in setOf(
                    "arrivals_channel_id", "display_name", "logo_url", "default_ui_mode",
                    "default_channel_id", "allow_member_channel_creation", "allow_member_invites",
                    "allow_link_previews", "can_invite", "can_create_channel", "can_manage_workspace"
                )
            }, "organisation_id", "state", "setup", "can_initialise", "id", "categories", "uncategorised_channels")
            val returnedOrganisation = uuid(root.getValue("organisation_id"))
            if (!TrustPolicy.canonicalNonNilUUID(organisationId) || returnedOrganisation != organisationId) refused()
            val state = when (root.getValue("state").stringValue()) {
                "not_initialised" -> WorkspaceState.NOT_INITIALISED
                "initialised" -> WorkspaceState.INITIALISED
                else -> refused()
            }
            val setup = setup(root.getValue("setup"))
            val canInitialise = (root.getValue("can_initialise") as? JsonValue.BooleanValue)?.value ?: refused()
            val canInvite = optionalBoolean(root, "can_invite")
            val canCreateChannel = optionalBoolean(root, "can_create_channel")
            val canManageWorkspace = optionalBoolean(root, "can_manage_workspace")
            val allowMemberChannelCreation = optionalBoolean(root, "allow_member_channel_creation") ?: false
            val allowMemberInvites = optionalBoolean(root, "allow_member_invites") ?: false
            val allowLinkPreviews = optionalBoolean(root, "allow_link_previews") ?: false
            val defaultUiMode = optionalBoundedString(root, "default_ui_mode", 32)
            val defaultChannelId = optionalNullableUuid(root, "default_channel_id")
            val displayName = optionalBoundedString(root, "display_name", 200)
            val logoUrl = optionalBoundedString(root, "logo_url", 2048)
            val id = root.getValue("id").let { if (it == JsonValue.NullValue) null else uuid(it) }
            val storedCategories = root.getValue("categories").arrayValue().map(::category)
            val storedUncategorised = root.getValue("uncategorised_channels").arrayValue().map(::channel)
            val arrivalsId = (root["arrivals_channel_id"] as? JsonValue.StringValue)?.value
            val priority: (WorkspaceChannel) -> Boolean = { it.id == arrivalsId || isArrivalsChannelName(it.name, it.templateKey) }
            val arrivals = (storedUncategorised + storedCategories.flatMap { it.channels }).filter(priority)
            val categories = storedCategories.map { category -> category.copy(channels = immutableCopy(category.channels.filterNot(priority))) }
            val uncategorised = arrivals + storedUncategorised.filterNot(priority)
            if (state == WorkspaceState.NOT_INITIALISED) {
                if (id != null || categories.isNotEmpty() || uncategorised.isNotEmpty()) refused()
            } else if (id == null || canInitialise) refused()
            if (canInitialise && setup.state != WorkspaceSetupState.READY) refused()
            return WorkspaceSnapshot(returnedOrganisation, state, setup, canInitialise, id,
                immutableCopy(categories), immutableCopy(uncategorised),
                canInvite, canCreateChannel, canManageWorkspace,
                allowMemberChannelCreation, allowMemberInvites, allowLinkPreviews,
                defaultUiMode, defaultChannelId, displayName, logoUrl)
        }

        private fun setup(value: JsonValue): WorkspaceSetup {
            val objectValue = value.objectValue()
            fields(objectValue, "state", "reason")
            val state = when (objectValue.getValue("state").stringValue()) {
                "pending" -> WorkspaceSetupState.PENDING
                "running" -> WorkspaceSetupState.RUNNING
                "ready" -> WorkspaceSetupState.READY
                "failed" -> WorkspaceSetupState.FAILED
                else -> refused()
            }
            val reason = when (val raw = objectValue.getValue("reason")) {
                JsonValue.NullValue -> null
                else -> when (raw.stringValue()) {
                    "awaiting_owner_confirmation" -> WorkspaceSetupReason.AWAITING_OWNER_CONFIRMATION
                    "issuer_untrusted" -> WorkspaceSetupReason.ISSUER_UNTRUSTED
                    "realm_job_failed" -> WorkspaceSetupReason.REALM_JOB_FAILED
                    else -> refused()
                }
            }
            if (reason == WorkspaceSetupReason.AWAITING_OWNER_CONFIRMATION && state != WorkspaceSetupState.PENDING) refused()
            if (reason in setOf(WorkspaceSetupReason.ISSUER_UNTRUSTED, WorkspaceSetupReason.REALM_JOB_FAILED) &&
                state != WorkspaceSetupState.FAILED) refused()
            return WorkspaceSetup(state, reason)
        }

        private fun category(value: JsonValue): WorkspaceCategory {
            val objectValue = value.objectValue()
            fields(objectValue, "id", "name", "template_key", "channels")
            return WorkspaceCategory(uuid(objectValue.getValue("id")), name(objectValue.getValue("name")),
                templateKey(objectValue.getValue("template_key")),
                immutableCopy(objectValue.getValue("channels").arrayValue().map(::channel)))
        }

        private fun channel(value: JsonValue): WorkspaceChannel {
            val objectValue = value.objectValue()
            val securityKeys = setOf("isConfidential", "is_confidential", "confidential")
            fields(objectValue.filterKeys { it !in securityKeys && it != "can_invite" }, "id", "kind", "name", "template_key", "topic", "lifecycle", "room_state")
            val flags = securityKeys.filter { it in objectValue }.map {
                (objectValue[it] as? JsonValue.BooleanValue)?.value ?: refused()
            }
            if (flags.distinct().size > 1) refused()
            val confidential = flags.firstOrNull()
            val canInvite = optionalBoolean(objectValue, "can_invite")
            val kind = when (objectValue.getValue("kind").stringValue()) {
                "text" -> ChannelKind.TEXT
                "audio" -> ChannelKind.AUDIO
                else -> refused()
            }
            val lifecycle = when (objectValue.getValue("lifecycle").stringValue()) {
                "active" -> WorkspaceChannelLifecycle.ACTIVE
                "archived" -> WorkspaceChannelLifecycle.ARCHIVED
                else -> refused()
            }
            val roomState = when (objectValue.getValue("room_state").stringValue()) {
                "pending" -> ChannelRoomState.PENDING
                "ready" -> ChannelRoomState.READY
                "failed" -> ChannelRoomState.FAILED
                else -> refused()
            }
            val topic = objectValue.getValue("topic").stringValue()
            if (topic.scalarCount() > 1024) refused()
            return WorkspaceChannel(uuid(objectValue.getValue("id")), kind, name(objectValue.getValue("name")),
                templateKey(objectValue.getValue("template_key")), topic, lifecycle, roomState, confidential, canInvite)
        }

        private fun optionalBoolean(value: Map<String, JsonValue>, key: String): Boolean? {
            val entry = value[key] ?: return null
            return (entry as? JsonValue.BooleanValue)?.value ?: refused()
        }

        private fun optionalBoundedString(value: Map<String, JsonValue>, key: String, maxScalars: Int): String? {
            val entry = value[key] ?: return null
            if (entry == JsonValue.NullValue) return null
            val text = (entry as? JsonValue.StringValue)?.value ?: refused()
            if (text.scalarCount() > maxScalars) refused()
            return text
        }

        private fun optionalNullableUuid(value: Map<String, JsonValue>, key: String): String? {
            val entry = value[key] ?: return null
            if (entry == JsonValue.NullValue) return null
            return uuid(entry)
        }

        private fun fields(value: Map<String, JsonValue>, vararg names: String) {
            if (value.keys != names.toSet()) refused()
        }

        private fun uuid(value: JsonValue): String = value.stringValue().also { if (!TrustPolicy.canonicalNonNilUUID(it)) refused() }

        private fun name(value: JsonValue): String = value.stringValue().also {
            if (it.isBlank() || it.scalarCount() !in 1..100) refused()
        }

        private fun templateKey(value: JsonValue): String? = if (value == JsonValue.NullValue) null
            else value.stringValue().also { if (!Regex("[a-z][a-z0-9_]{0,31}").matches(it)) refused() }
    }
}
