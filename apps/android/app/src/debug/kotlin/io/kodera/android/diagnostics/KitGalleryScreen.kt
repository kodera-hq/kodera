package io.kodera.android.diagnostics

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import io.kodera.android.ui.kit.KAvatar
import io.kodera.android.ui.kit.KBanner
import io.kodera.android.ui.kit.KBannerTone
import io.kodera.android.ui.kit.KButton
import io.kodera.android.ui.kit.KButtonSize
import io.kodera.android.ui.kit.KButtonVariant
import io.kodera.android.ui.kit.KCard
import io.kodera.android.ui.kit.KChannelKind
import io.kodera.android.ui.kit.KChannelRow
import io.kodera.android.ui.kit.KEmptyState
import io.kodera.android.ui.kit.KIcon
import io.kodera.android.ui.kit.KIconButton
import io.kodera.android.ui.kit.KIconName
import io.kodera.android.ui.kit.KListDivider
import io.kodera.android.ui.kit.KListGroup
import io.kodera.android.ui.kit.KMarkTile
import io.kodera.android.ui.kit.KMentionBadge
import io.kodera.android.ui.kit.KPresenceDot
import io.kodera.android.ui.kit.KPresenceStatus
import io.kodera.android.ui.kit.KSectionHeader
import io.kodera.android.ui.kit.KSettingsRow
import io.kodera.android.ui.kit.KSettingsRowAccessory
import io.kodera.android.ui.kit.KSheet
import io.kodera.android.ui.kit.KSkeleton
import io.kodera.android.ui.kit.KTextField
import io.kodera.android.ui.kit.KToast
import io.kodera.android.ui.kit.KToastHost
import io.kodera.android.ui.kit.KToastTone
import io.kodera.android.ui.kit.KUnreadDot
import io.kodera.android.ui.theme.KoderaTheme
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens
import io.kodera.tokens.KoderaTokens.Space

@Composable
internal fun galleryText(english: String, french: String): String =
    if (LocalLocale.current.platformLocale.language.equals("fr", ignoreCase = true)) french else english

@Composable
internal fun KitGalleryScreen(onBack: () -> Unit) {
    var selectedTheme by remember { mutableStateOf(KoderaTokens.Theme.Dark) }
    var showsSheet by remember { mutableStateOf(false) }
    var showsLiveToast by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)

    KoderaTheme(themeOverride = selectedTheme) {
        val palette = LocalKoderaPalette.current
        Box(Modifier.fillMaxSize().background(palette.page).windowInsetsPadding(WindowInsets.safeDrawing)) {
            Column(
                modifier = Modifier.align(Alignment.TopCenter).widthIn(max = Space.shellDocumentMinWidth)
                    .fillMaxSize().verticalScroll(rememberScrollState()).padding(
                        PaddingValues(start = Space.s4, top = Space.s4, end = Space.s4, bottom = Space.s12 * 2),
                    ),
                verticalArrangement = Arrangement.spacedBy(Space.s4),
            ) {
                KIconButton(KIconName.Back, galleryText("Back", "Retour"), onBack)
                Text(
                    text = galleryText("Interface preview", "Aperçu de l’interface"),
                    modifier = Modifier.semantics { heading() },
                    color = palette.ink,
                    style = NativeTypography.mobile.headline,
                )
                GalleryThemes(selectedTheme, onSelect = { selectedTheme = it })
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s2)) {
                    KButton(galleryText("Open sheet preview", "Ouvrir l’aperçu du panneau"), { showsSheet = true })
                    KButton(
                        label = galleryText("Show live toast", "Afficher une notification"),
                        onClick = { showsLiveToast = !showsLiveToast },
                        modifier = Modifier.semantics { selected = showsLiveToast },
                        variant = if (showsLiveToast) KButtonVariant.Primary else KButtonVariant.Secondary,
                    )
                }
                GalleryControls()
                GalleryPeople()
                GalleryFeedback()
                GalleryLists()
            }
            Box(
                Modifier.align(Alignment.BottomCenter).widthIn(max = Space.shellDocumentMinWidth)
                    .padding(Space.s4),
            ) {
                KToastHost(
                    visible = showsLiveToast,
                    message = galleryText("Your changes were saved.", "Vos modifications ont été enregistrées."),
                    actionLabel = galleryText("Undo", "Annuler"),
                    onAction = { showsLiveToast = false },
                    onDismiss = { showsLiveToast = false },
                )
            }
        }
        if (showsSheet) {
            KSheet(
                onDismissRequest = { showsSheet = false },
                title = galleryText("Notification options", "Options de notification"),
                subtitle = galleryText("Choose what you want to hear about.", "Choisissez ce qui vous intéresse."),
            ) {
                var mentionsOnly by remember { mutableStateOf(false) }
                KListGroup {
                    KSettingsRow(
                        title = galleryText("All messages", "Tous les messages"),
                        accessory = if (mentionsOnly) KSettingsRowAccessory.None else KSettingsRowAccessory.Checkmark,
                        onClick = { mentionsOnly = false },
                    )
                    KListDivider()
                    KSettingsRow(
                        title = galleryText("Mentions only", "Uniquement les mentions"),
                        accessory = if (mentionsOnly) KSettingsRowAccessory.Checkmark else KSettingsRowAccessory.None,
                        onClick = { mentionsOnly = true },
                    )
                }
                KButton(galleryText("Done", "Terminé"), { showsSheet = false }, fullWidth = true)
            }
        }
    }
}

@Composable
private fun GalleryThemes(selectedTheme: KoderaTokens.Theme, onSelect: (KoderaTokens.Theme) -> Unit) {
    KSectionHeader(galleryText("Appearance", "Apparence"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s2)) {
        val themes = listOf(
            KoderaTokens.Theme.Dark to galleryText("Dark", "Sombre"),
            KoderaTokens.Theme.Black to galleryText("Black", "Noir"),
            KoderaTokens.Theme.Light to galleryText("Light", "Clair"),
        )
        for ((theme, label) in themes) {
            val isSelected = selectedTheme == theme
            KButton(
                label = label,
                onClick = { onSelect(theme) },
                modifier = Modifier.semantics { selected = isSelected },
                variant = if (isSelected) KButtonVariant.Primary else KButtonVariant.Secondary,
            )
        }
    }
}

@Composable
private fun GalleryControls() {
    var name by remember { mutableStateOf("") }
    var markedRead by remember { mutableStateOf(false) }
    KSectionHeader(galleryText("Buttons and fields", "Boutons et champs"))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Space.s3),
        verticalArrangement = Arrangement.spacedBy(Space.s2),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        KMarkTile(contentDescription = "Kodera")
        KIcon(KIconName.Chat, contentDescription = galleryText("Conversation", "Conversation"))
        KIconButton(
            KIconName.Check,
            galleryText("Mark as read", "Marquer comme lu"),
            onClick = { markedRead = !markedRead },
            selected = markedRead,
        )
        KButton(galleryText("Save", "Enregistrer"), {}, size = KButtonSize.Lg)
        KButton(galleryText("Edit", "Modifier"), {}, variant = KButtonVariant.Secondary, size = KButtonSize.Md)
        KButton(galleryText("Skip", "Passer"), {}, variant = KButtonVariant.Tertiary, size = KButtonSize.Sm)
        KButton(galleryText("Delete", "Supprimer"), {}, variant = KButtonVariant.Destructive)
        KButton(galleryText("Sending", "Envoi en cours"), {}, loading = true)
    }
    KTextField(
        value = name,
        onValueChange = { name = it },
        modifier = Modifier.fillMaxWidth(),
        label = galleryText("Display name", "Nom affiché"),
        placeholder = galleryText("Enter your name", "Saisissez votre nom"),
        clearContentDescription = galleryText("Clear name", "Effacer le nom"),
        onClear = { name = "" },
    )
}

@Composable
private fun GalleryPeople() {
    val palette = LocalKoderaPalette.current
    KSectionHeader(galleryText("People and messages", "Personnes et messages"))
    KCard(modifier = Modifier.fillMaxWidth(), elevated = true) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.s3),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            KAvatar("Camille Martin", contentDescription = "Camille Martin")
            KPresenceDot(KPresenceStatus.Online, palette.surface, contentDescription = galleryText("Online", "En ligne"))
            KUnreadDot(contentDescription = galleryText("Unread", "Non lu"))
            KMentionBadge(3, contentDescription = galleryText("3 mentions", "3 mentions"))
        }
    }
}

@Composable
private fun GalleryFeedback() {
    KSectionHeader(galleryText("Banners", "Bandeaux"))
    KBanner(galleryText("New messages are available.", "De nouveaux messages sont disponibles."), KBannerTone.Info)
    KBanner(galleryText("Your message was sent.", "Votre message a été envoyé."), KBannerTone.Ok)
    KBanner(galleryText("You are offline.", "Vous êtes hors ligne."), KBannerTone.Warn)
    KBanner(galleryText("The message could not be sent.", "Le message n’a pas pu être envoyé."), KBannerTone.Error)

    KSectionHeader(galleryText("Notifications", "Notifications"))
    KToast(galleryText("New messages are available.", "De nouveaux messages sont disponibles."), liveRegion = false)
    KToast(galleryText("Your message was sent.", "Votre message a été envoyé."), tone = KToastTone.Ok, liveRegion = false)
    KToast(galleryText("You are offline.", "Vous êtes hors ligne."), tone = KToastTone.Warn, liveRegion = false)
    KToast(
        galleryText("The message could not be sent.", "Le message n’a pas pu être envoyé."),
        tone = KToastTone.Error,
        liveRegion = false,
    )

    KSectionHeader(galleryText("While messages load", "Pendant le chargement des messages"))
    KSkeleton()
    KSkeleton(width = Space.shellRailWidth)
    KEmptyState(
        icon = KIconName.Chat,
        title = galleryText("No messages yet", "Aucun message pour le moment"),
        body = galleryText("Start the conversation with a message.", "Lancez la discussion avec un message."),
    )
}

@Composable
private fun GalleryLists() {
    var collapsed by remember { mutableStateOf(false) }
    var selectedChannel by remember { mutableStateOf(0) }
    var showPreviews by remember { mutableStateOf(true) }
    KSectionHeader(
        title = galleryText("Channels", "Salons"),
        isCollapsed = collapsed,
        onToggle = { collapsed = !collapsed },
    )
    if (!collapsed) {
        KListGroup {
            KChannelRow(galleryText("General", "Général"), { selectedChannel = 0 }, isSelected = selectedChannel == 0)
            KListDivider()
            KChannelRow(
                galleryText("Project updates", "Nouvelles du projet"),
                { selectedChannel = 1 },
                isUnread = true,
                isSelected = selectedChannel == 1,
            )
            KListDivider()
            KChannelRow(
                galleryText("Team chat", "Discussion d’équipe"),
                { selectedChannel = 2 },
                kind = KChannelKind.PrivateText,
                mentionCount = 3,
                isSelected = selectedChannel == 2,
            )
            KListDivider()
            KChannelRow(
                galleryText("Announcements", "Annonces"),
                { selectedChannel = 3 },
                kind = KChannelKind.ReadOnly,
                isMuted = true,
                isSelected = selectedChannel == 3,
            )
            KListDivider()
            KChannelRow(
                galleryText("Voice lounge", "Salon vocal"),
                {},
                kind = KChannelKind.Voice,
                isVoiceSoon = true,
                trailingBadgeText = galleryText("Coming soon", "Bientôt disponible"),
            )
            KListDivider()
            KChannelRow(
                galleryText("Around me", "Autour de moi"),
                { selectedChannel = 4 },
                subtitle = galleryText("3 people nearby", "3 personnes à proximité"),
                kind = KChannelKind.AroundMe,
                isSelected = selectedChannel == 4,
            )
            KListDivider()
            KChannelRow(
                galleryText("Daily catch-up", "Point quotidien"),
                { selectedChannel = 5 },
                kind = KChannelKind.Voice,
                isSelected = selectedChannel == 5,
            )
        }
    }
    KListGroup(header = galleryText("Settings", "Réglages")) {
        KSettingsRow(
            title = galleryText("Message previews", "Aperçu des messages"),
            icon = KIconName.Chat,
            accessory = if (showPreviews) KSettingsRowAccessory.Checkmark else KSettingsRowAccessory.None,
            onClick = { showPreviews = !showPreviews },
        )
        KListDivider()
        KSettingsRow(
            title = galleryText("Language", "Langue"),
            value = galleryText("English", "Français"),
        )
    }
}
