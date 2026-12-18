package io.kodera.android.app

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceState
import io.kodera.android.diagnostics.DeveloperDiagnostics
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.session.SessionPhase
import io.kodera.android.session.WorkspaceViewState
import java.net.URI
import java.net.URLDecoder

sealed interface DeepLinkOutcome {
    data object Unsupported : DeepLinkOutcome
}

sealed interface DeepLinkTarget : DeepLinkOutcome {
    val organisationSlug: String?
    data class Channel(override val organisationSlug: String, val channelId: String, val eventId: String?) : DeepLinkTarget
    data class JoinWorkspace(override val organisationSlug: String) : DeepLinkTarget
    data class WorkspaceInvite(val code: String) : DeepLinkTarget {
        override val organisationSlug: String? = null
    }
    data class OrgInvitation(
        val organisationId: String,
        override val organisationSlug: String,
        val token: String,
    ) : DeepLinkTarget
}

/** A navigation request only: it carries no issuer, origin, credentials or membership authority. */
data class PendingDeepLink(val target: DeepLinkTarget)

/** Pure parsing. Host admission comes from the caller, never from link contents. */
object DeepLinkParser {
    fun parse(value: String, allowedHosts: Set<String>): DeepLinkOutcome? {
        if (value.length !in 1..2048 || value.any { it.code <= 32 || it.code >= 127 || it == '\\' }) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host !in allowedHosts || uri.rawUserInfo != null ||
            uri.port !in setOf(-1, 443) || uri.isOpaque) return null
        if (uri.rawAuthority != uri.host && uri.rawAuthority != "${uri.host}:443") return null
        // Reject hostile paths before classifying unsupported mobile routes.
        val path = uri.rawPath ?: return null
        if ('%' in path || "//" in path || path.split('/').any { it == "." || it == ".." } ||
            path == "/espace/callback" || path.startsWith("/espace/callback/")) return null
        val decodedQuery = uri.rawQuery?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() ?: return null }
        if (decodedQuery?.any { it.code < 32 || it.code >= 127 || it == '\\' } == true) return null
        val parts = path.split('/')
        // Workspace invite code via `/join#<code>` (matching Web `joinRoute`).
        if (parts.size == 2 && parts[0].isEmpty() && parts[1] == "join") {
            val rawCode = uri.rawFragment
            if (rawCode == null || uri.rawQuery != null || !validInviteCode(rawCode)) return null
            return DeepLinkTarget.WorkspaceInvite(rawCode)
        }
        // Workspace invite code via `/invite/<code>`.
        if (parts.size == 3 && parts[0].isEmpty() && parts[1] == "invite") {
            if (!validInviteCode(parts[2]) || uri.rawQuery != null || uri.rawFragment != null) return null
            return DeepLinkTarget.WorkspaceInvite(parts[2])
        }
        // Organisation email invitation via `/invitations/accept/<organisationId>/<slug>#<token>` or `?token=<token>`.
        if (parts.size == 5 && parts[0].isEmpty() && parts[1] == "invitations" && parts[2] == "accept") {
            val orgId = parts[3]
            val slug = parts[4]
            if (!TrustPolicy.canonicalNonNilUUID(orgId) || !TrustPolicy.canonicalSlug(slug)) return null
            val token = when {
                uri.rawFragment != null && uri.rawQuery == null -> uri.rawFragment
                uri.rawQuery != null && uri.rawFragment == null && uri.rawQuery.startsWith("token=") &&
                    '&' !in uri.rawQuery && '+' !in uri.rawQuery ->
                    runCatching { URLDecoder.decode(uri.rawQuery.removePrefix("token="), "UTF-8") }.getOrNull()
                else -> null
            } ?: return null
            if (!validOrgInviteToken(token)) return null
            return DeepLinkTarget.OrgInvitation(orgId, slug, token)
        }
        if (parts.size == 3 && parts[0].isEmpty() && parts[1] == "join") {
            if (!TrustPolicy.canonicalSlug(parts[2]) || uri.rawQuery != null || uri.rawFragment != null) return null
            return DeepLinkTarget.JoinWorkspace(parts[2])
        }
        val channelId = when {
            parts.size == 4 && parts[0].isEmpty() && parts[2] == "workspace" -> {
                if (!TrustPolicy.canonicalSlug(parts[1])) return null
                val section = parts[3]
                if (!TrustPolicy.canonicalNonNilUUID(section)) {
                    // Web sections are names; numeric and all-hex probes remain invalid channel IDs.
                    return if (section.length in 1..32 && section.all { it in 'a'..'z' || it == '-' } &&
                        section.first() in 'a'..'z' && section.last() in 'a'..'z' &&
                        !section.all { it in 'a'..'f' || it == '-' }) DeepLinkOutcome.Unsupported else null
                }
                section
            }
            parts.size == 5 && parts[0].isEmpty() && parts[2] == "workspace" && parts[3] == "channels" -> parts[4]
            else -> return DeepLinkOutcome.Unsupported
        }
        if (uri.rawFragment != null || !TrustPolicy.canonicalSlug(parts[1]) || !TrustPolicy.canonicalNonNilUUID(channelId)) return null
        val event = uri.rawQuery?.let { query ->
            if (!query.startsWith("event=") || '&' in query || '+' in query) return null
            val decoded = runCatching { URLDecoder.decode(query.removePrefix("event="), "UTF-8") }.getOrNull() ?: return null
            if (!validEventId(decoded)) return null
            decoded
        }
        return DeepLinkTarget.Channel(parts[1], channelId, event)
    }

    fun validEventId(value: String): Boolean = value.length in 2..255 && value.first() == '$' &&
        value.drop(1).all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_-.~:+/=" }

    fun validInviteCode(value: String): Boolean = value.length in 8..128 &&
        value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

    fun validOrgInviteToken(value: String): Boolean = value.length in 32..256 &&
        value.all { it.code in 0x21..0x7E && it != '\\' }
}

sealed interface AppRoute {
    data object ChannelList : AppRoute
    data object Messages : AppRoute
    data class Conversation(
        val organisationId: String,
        val channelId: String,
        val focusEventId: String? = null,
        val directRoomId: String? = null,
    ) : AppRoute
    data object AroundMe : AppRoute
    data object You : AppRoute
    data object Appearance : AppRoute
    data object Diagnostics : AppRoute
}

enum class AppTab { CHANNELS, MESSAGES, AROUND_ME, YOU }

/** Signed-in navigation only. Authentication is rendered by the Activity outside this router. */
class AppRouter {
    var selectedTab by mutableStateOf(AppTab.CHANNELS)
        private set
    var conversation by mutableStateOf<AppRoute.Conversation?>(null)
        private set
    private var youRoute by mutableStateOf<AppRoute>(AppRoute.You)
    var pendingDeepLink by mutableStateOf<PendingDeepLink?>(null)
        private set
    var pendingInviteTarget by mutableStateOf<DeepLinkTarget?>(null)
        private set
    var otherWorkspaceNotice by mutableStateOf(false)
        private set
    var unsupportedNotice by mutableStateOf(false)
        private set
    private var fenceId: String? = null
    private var organisationId: String? = null

    val route: AppRoute get() = when (selectedTab) {
        AppTab.CHANNELS -> conversation?.takeIf { it.directRoomId == null } ?: AppRoute.ChannelList
        AppTab.MESSAGES -> conversation?.takeIf { it.directRoomId != null } ?: AppRoute.Messages
        AppTab.AROUND_ME -> AppRoute.AroundMe
        AppTab.YOU -> youRoute
    }
    val canGoBack: Boolean get() = route != AppRoute.ChannelList

    fun dismissDeepLinkNotice() { otherWorkspaceNotice = false; unsupportedNotice = false }

    fun dismissPendingInvite() { pendingInviteTarget = null }

    fun select(tab: AppTab) { dismissDeepLinkNotice(); selectedTab = tab }

    fun openConversation(target: AppRoute.Conversation) {
        dismissDeepLinkNotice()
        conversation = target
        selectedTab = if (target.directRoomId != null) AppTab.MESSAGES else AppTab.CHANNELS
    }

    fun synchronizeConversation(target: AppRoute.Conversation?) {
        if (target == null) conversation = null
        else if (conversation?.let {
                it.organisationId == target.organisationId &&
                    it.channelId == target.channelId &&
                    it.directRoomId == target.directRoomId
            } != true) {
            openConversation(target)
        }
    }

    fun openAppearance() { dismissDeepLinkNotice(); youRoute = AppRoute.Appearance; selectedTab = AppTab.YOU }

    fun openDiagnostics() {
        if (DeveloperDiagnostics.available) { dismissDeepLinkNotice(); youRoute = AppRoute.Diagnostics; selectedTab = AppTab.YOU }
    }

    /** A modal's own window handles Back before this callback; IME dismissal stays with the system. */
    fun back(closeChannel: () -> Unit, closeSheet: (() -> Unit)? = null,
             closeComposer: (() -> Unit)? = null, imeVisible: Boolean = false): Boolean = when {
        closeSheet != null -> { closeSheet(); true }
        closeComposer != null -> { closeComposer(); true }
        imeVisible -> false
        route is AppRoute.Conversation -> { dismissDeepLinkNotice(); conversation = null; closeChannel(); true }
        route == AppRoute.Appearance || route == AppRoute.Diagnostics -> { dismissDeepLinkNotice(); youRoute = AppRoute.You; true }
        selectedTab != AppTab.CHANNELS -> { select(AppTab.CHANNELS); true }
        else -> false
    }

    fun reset(closeChannel: () -> Unit, clearPending: Boolean = true) {
        conversation = null
        selectedTab = AppTab.CHANNELS
        youRoute = AppRoute.You
        if (clearPending) {
            dismissDeepLinkNotice()
            pendingDeepLink = null
            pendingInviteTarget = null
        } else {
            otherWorkspaceNotice = false
        }
        closeChannel()
    }

    /** Null workspace during a foreground reread is not a new organisation. */
    fun bindFence(nextFence: String?, nextOrganisation: String?, closeChannel: () -> Unit) {
        if (fenceId == null && nextFence != null) {
            fenceId = nextFence
            organisationId = nextOrganisation
            return
        }
        if (fenceId != nextFence || (organisationId != null && nextOrganisation != null && organisationId != nextOrganisation)) {
            reset(closeChannel, clearPending = fenceId != null)
            organisationId = null
        }
        fenceId = nextFence
        if (nextOrganisation != null) organisationId = nextOrganisation
    }

    fun offer(outcome: DeepLinkOutcome) {
        dismissDeepLinkNotice()
        when (outcome) {
            is DeepLinkTarget -> pendingDeepLink = PendingDeepLink(outcome)
            DeepLinkOutcome.Unsupported -> {
                pendingDeepLink = null
                unsupportedNotice = true
            }
        }
    }

    /** Entry owns the slug after prefilling; subsequent edits and sign-in cannot replay this join. */
    fun consumeEntryJoin(prefill: (String) -> Unit) {
        val target = pendingDeepLink?.target as? DeepLinkTarget.JoinWorkspace ?: return
        pendingDeepLink = null
        dismissDeepLinkNotice()
        prefill(target.organisationSlug)
    }

    /** Invalid input deliberately leaves the single pending slot untouched. */
    fun receive(value: String, allowedHosts: Set<String>): Boolean {
        val target = DeepLinkParser.parse(value, allowedHosts) ?: return false
        offer(target)
        return true
    }

    fun consume(workspace: WorkspaceViewState, trustedSlug: String?,
                openChannel: (WorkspaceChannel, String) -> Boolean) {
        val target = pendingDeepLink?.target ?: return
        if (target is DeepLinkTarget.WorkspaceInvite || target is DeepLinkTarget.OrgInvitation) {
            pendingDeepLink = null
            dismissDeepLinkNotice()
            pendingInviteTarget = target
            return
        }
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return
        if (snapshot.state != WorkspaceState.INITIALISED || snapshot.setup.state != WorkspaceSetupState.READY ||
            trustedSlug == null) return
        pendingDeepLink = null
        dismissDeepLinkNotice()
        otherWorkspaceNotice = target.organisationSlug != trustedSlug
        if (otherWorkspaceNotice) return
        if (target is DeepLinkTarget.Channel) {
            val channel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap { it.channels })
                .firstOrNull { it.id == target.channelId && it.kind == ChannelKind.TEXT &&
                    it.lifecycle == WorkspaceChannelLifecycle.ACTIVE } ?: return
            if (openChannel(channel, snapshot.organisationId)) {
                openConversation(AppRoute.Conversation(snapshot.organisationId, channel.id, target.eventId))
            }
        } else {
            // Joining needs authenticated membership; a link can only show this already selected workspace.
            select(AppTab.CHANNELS)
        }
    }

    companion object {
        val Saver = listSaver<AppRouter, String>(
            save = { router ->
                val target = router.pendingDeepLink?.target
                val inviteKind = when (target) {
                    is DeepLinkTarget.WorkspaceInvite -> "ws-invite"
                    is DeepLinkTarget.OrgInvitation -> "org-invite"
                    else -> ""
                }
                val inviteSecret = when (target) {
                    is DeepLinkTarget.WorkspaceInvite -> target.code
                    is DeepLinkTarget.OrgInvitation -> "${target.organisationId}|${target.token}"
                    else -> ""
                }
                listOf(router.selectedTab.name, router.conversation?.organisationId.orEmpty(),
                    router.conversation?.channelId.orEmpty(), router.conversation?.focusEventId.orEmpty(),
                    when (router.youRoute) { AppRoute.Diagnostics -> "diagnostics"; AppRoute.Appearance -> "appearance"; else -> "you" },
                    router.fenceId.orEmpty(), router.organisationId.orEmpty(), router.otherWorkspaceNotice.toString(),
                    target?.organisationSlug.orEmpty(), (target as? DeepLinkTarget.Channel)?.channelId.orEmpty(),
                    (target as? DeepLinkTarget.Channel)?.eventId.orEmpty(), router.unsupportedNotice.toString(),
                    router.conversation?.directRoomId.orEmpty(), inviteKind, inviteSecret)
            },
            restore = { saved -> AppRouter().apply {
                selectedTab = AppTab.valueOf(saved[0])
                if (saved[1].isNotEmpty()) {
                    conversation = AppRoute.Conversation(
                        organisationId = saved[1],
                        channelId = saved[2],
                        focusEventId = saved[3].ifEmpty { null },
                        directRoomId = saved.getOrNull(12).orEmpty().ifEmpty { null },
                    )
                }
                youRoute = when (saved[4]) {
                    "diagnostics" -> if (DeveloperDiagnostics.available) AppRoute.Diagnostics else AppRoute.You
                    "appearance" -> AppRoute.Appearance
                    else -> AppRoute.You
                }
                fenceId = saved[5].ifEmpty { null }
                organisationId = saved[6].ifEmpty { null }
                otherWorkspaceNotice = saved[7].toBoolean()
                unsupportedNotice = saved.getOrNull(11).toBoolean()
                val inviteKind = saved.getOrNull(13).orEmpty()
                val inviteSecret = saved.getOrNull(14).orEmpty()
                if (inviteKind == "ws-invite" && inviteSecret.isNotEmpty()) {
                    pendingDeepLink = PendingDeepLink(DeepLinkTarget.WorkspaceInvite(inviteSecret))
                } else if (inviteKind == "org-invite" && '|' in inviteSecret && saved[8].isNotEmpty()) {
                    val parts = inviteSecret.split('|', limit = 2)
                    if (parts.size == 2) {
                        pendingDeepLink = PendingDeepLink(DeepLinkTarget.OrgInvitation(parts[0], saved[8], parts[1]))
                    }
                } else if (saved[8].isNotEmpty()) {
                    pendingDeepLink = PendingDeepLink(
                        if (saved[9].isEmpty()) DeepLinkTarget.JoinWorkspace(saved[8])
                        else DeepLinkTarget.Channel(saved[8], saved[9], saved[10].ifEmpty { null })
                    )
                }
            } },
        )
    }
}

@Composable
fun rememberAppRouter(): AppRouter = rememberSaveable(saver = AppRouter.Saver) { AppRouter() }

@Composable
internal fun SignInBackHandler(phase: SessionPhase, cancelSignIn: () -> Unit) {
    BackHandler(enabled = phase == SessionPhase.SigningIn, onBack = cancelSignIn)
}
