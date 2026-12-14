#if DEBUG
import SwiftUI

/// Plain-language EN/FR strings kept strictly inside `#if DEBUG` so zero gallery copy ships in Release bundles.
enum KitGalleryCopy {
    private static var isFrench: Bool {
        Bundle.main.preferredLocalizations.first?.lowercased().hasPrefix("fr") == true
    }

    static func text(en: String, fr: String) -> String {
        isFrench ? fr : en
    }

    static var navigationTitle: String {
        text(en: "Interface kit gallery", fr: "Galerie des composants")
    }
}

/// Development-only interactive gallery showcasing every Phase 1 UI kit primitive
/// across Dark, Black (OLED), and Light themes for visual and Dynamic Type (AX3+) inspection.
@MainActor
struct KitGalleryView: View {
    static let previewThemes: [KoderaTokens.Theme] = [.dark, .black, .light]

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var selectedTheme: KoderaTokens.Theme
    @State private var sampleInput = ""
    @State private var collapsedSection = false
    @State private var showsSheet = false
    @State private var showsLiveToast = false

    init(initialTheme: KoderaTokens.Theme = .dark) {
        _selectedTheme = State(initialValue: initialTheme)
    }

    var body: some View {
        let activeTheme = KoderaTheme(theme: selectedTheme)
        let palette = activeTheme.palette

        ScrollView {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s6) {
                themePicker()
                foundationsSection(palette: palette)
                controlsSection()
                identityAndFeedbackSection(palette: palette)
                listsAndSettingsSection()
            }
            .padding(KoderaTokens.Space.s4)
            .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth, alignment: .leading)
            .frame(maxWidth: .infinity)
        }
        .background(palette.page.ignoresSafeArea())
        .overlay(alignment: .bottom) {
            if showsLiveToast {
                let dismissAnimation: Animation = KoderaMotion.snappy(reduceMotion: reduceMotion)
                    ?? .easeInOut(duration: KoderaTokens.Duration.fast)
                KToast(
                    message: KitGalleryCopy.text(
                        en: "Invite link ready to share.",
                        fr: "Lien d'invitation prêt à être partagé."
                    ),
                    tone: .ok,
                    actionLabel: KitGalleryCopy.text(en: "Undo", fr: "Annuler"),
                    onAction: { withAnimation(dismissAnimation) { showsLiveToast = false } },
                    onDismiss: { withAnimation(dismissAnimation) { showsLiveToast = false } },
                    announcesOnAppear: true
                )
                .padding(.horizontal, KoderaTokens.Space.s4)
                .padding(.bottom, KoderaTokens.Space.s4)
            }
        }
        .koderaTheme(activeTheme)
        .navigationTitle(Text(verbatim: KitGalleryCopy.navigationTitle))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showsSheet) {
            KSheetContainer(
                title: KitGalleryCopy.text(en: "Sheet preview", fr: "Aperçu de feuille"),
                subtitle: KitGalleryCopy.text(
                    en: "Sample modal sheet for reviewing spacing and large text",
                    fr: "Exemple de feuille pour vérifier les marges et grands textes"
                ),
                onDismiss: { showsSheet = false }
            ) {
                KBanner(
                    Text(verbatim: KitGalleryCopy.text(
                        en: "This preview follows the selected gallery theme and wraps cleanly at large text sizes.",
                        fr: "Cet aperçu suit le thème sélectionné et reste lisible aux grandes tailles de texte."
                    )),
                    tone: .info
                )
                KButton(
                    Text(verbatim: KitGalleryCopy.text(en: "Close", fr: "Fermer")),
                    variant: .primary,
                    fullWidth: true
                ) {
                    showsSheet = false
                }
            }
            .kSheetChrome(detents: [.medium, .large])
            .koderaTheme(activeTheme)
        }
    }

    private func themePicker() -> some View {
        KListGroup(header: KitGalleryCopy.text(en: "Preview theme", fr: "Thème de prévisualisation")) {
            ForEach(Array(Self.previewThemes.enumerated()), id: \.element) { index, theme in
                if index > 0 {
                    KListDivider()
                }
                KSettingsRow(
                    title: themeLabel(for: theme),
                    accessory: selectedTheme == theme ? .checkmark : .none,
                    action: { selectedTheme = theme }
                )
            }
        }
    }

    private func foundationsSection(palette: KoderaTokens.Palette) -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            KSectionHeader(KitGalleryCopy.text(en: "Foundations & Icons", fr: "Fondations et icônes"))
            KCard {
                HStack(spacing: KoderaTokens.Space.s3) {
                    KMarkTile(size: .sm)
                    KMarkTile(size: .md)
                    KMarkTile(size: .lg)
                }

                LazyVGrid(
                    columns: [GridItem(.adaptive(minimum: KoderaTokens.Mobile.HitTarget.minimum))],
                    spacing: KoderaTokens.Space.s2
                ) {
                    ForEach(KIconName.allCases) { icon in
                        KIcon(icon, size: .md)
                            .foregroundStyle(palette.ink2)
                            .frame(
                                width: KoderaTokens.Mobile.Icon.xl,
                                height: KoderaTokens.Mobile.Icon.xl
                            )
                    }
                }
            }
        }
    }

    private func controlsSection() -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            KSectionHeader(KitGalleryCopy.text(en: "Controls", fr: "Contrôles"))
            KCard(isElevated: true) {
                KButton(
                    Text(verbatim: KitGalleryCopy.text(en: "Primary action", fr: "Action principale")),
                    variant: .primary,
                    size: .lg,
                    fullWidth: true,
                    action: {}
                )
                KButton(
                    Text(verbatim: KitGalleryCopy.text(en: "Secondary action", fr: "Action secondaire")),
                    variant: .secondary,
                    size: .md,
                    fullWidth: true,
                    action: {}
                )
                HStack(spacing: KoderaTokens.Space.s2) {
                    KButton(
                        Text(verbatim: KitGalleryCopy.text(en: "Tertiary", fr: "Tertiaire")),
                        variant: .tertiary,
                        size: .sm,
                        action: {}
                    )
                    KButton(
                        Text(verbatim: KitGalleryCopy.text(en: "Delete", fr: "Supprimer")),
                        variant: .destructive,
                        size: .sm,
                        action: {}
                    )
                    KIconButton(
                        .settings,
                        accessibilityLabel: Text(verbatim: KitGalleryCopy.text(en: "Settings", fr: "Paramètres")),
                        action: {}
                    )
                }
                KButton(
                    Text(verbatim: KitGalleryCopy.text(en: "Working", fr: "En cours")),
                    variant: .primary,
                    isLoading: true,
                    fullWidth: true,
                    action: {}
                )
                KTextField(
                    text: $sampleInput,
                    label: Text(verbatim: KitGalleryCopy.text(en: "Workspace name", fr: "Nom d'espace")),
                    prompt: Text(verbatim: KitGalleryCopy.text(en: "community", fr: "communaute"))
                )
                KTextField(
                    text: .constant("invalid"),
                    label: Text(verbatim: KitGalleryCopy.text(en: "Address", fr: "Adresse")),
                    errorMessage: Text(verbatim: KitGalleryCopy.text(en: "Unrecognized format.", fr: "Format non reconnu."))
                )
            }
        }
    }

    private func identityAndFeedbackSection(palette: KoderaTokens.Palette) -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            KSectionHeader(KitGalleryCopy.text(en: "Identity & Feedback", fr: "Identité et retours"))
            KCard {
                HStack(spacing: KoderaTokens.Space.s3) {
                    KAvatar(name: "Élodie Moreau", identity: "Élodie Moreau", size: .md)
                        .overlay(alignment: .bottomTrailing) {
                            KPresenceDot(status: .online, ringColor: palette.surface)
                        }
                    KAvatar(name: "Camille", identity: "camille@kodera.io", size: .lg, variant: .admin)
                    KAvatar(
                        name: KitGalleryCopy.text(en: "Guest", fr: "Invité"),
                        size: .sm,
                        variant: .pending
                    )
                    KUnreadDot()
                    KMentionBadge(count: 14)
                    KMentionBadge(count: 120)
                }

                KBanner(
                    Text(verbatim: KitGalleryCopy.text(en: "Service update available.", fr: "Information de service.")),
                    tone: .info,
                    actionLabel: Text(verbatim: KitGalleryCopy.text(en: "View", fr: "Voir")),
                    onAction: {}
                )
                KBanner(
                    Text(verbatim: KitGalleryCopy.text(en: "Unstable connection.", fr: "Connexion instable.")),
                    tone: .warn,
                    actionLabel: Text(verbatim: KitGalleryCopy.text(en: "Try again", fr: "Réessayer")),
                    onAction: {}
                )
                KBanner(
                    Text(verbatim: KitGalleryCopy.text(en: "Couldn't send message.", fr: "Impossible d'envoyer le message.")),
                    tone: .error
                )
                KBanner(
                    Text(verbatim: KitGalleryCopy.text(en: "Changes saved.", fr: "Modifications enregistrées.")),
                    tone: .ok
                )

                KToast(
                    message: KitGalleryCopy.text(en: "Link copied.", fr: "Lien copié."),
                    tone: .neutral,
                    actionLabel: KitGalleryCopy.text(en: "Undo", fr: "Annuler"),
                    onAction: {},
                    onDismiss: {},
                    announcesOnAppear: false
                )
                KToast(
                    message: KitGalleryCopy.text(en: "Preferences saved.", fr: "Préférences enregistrées."),
                    tone: .ok,
                    announcesOnAppear: false
                )
                KToast(
                    message: KitGalleryCopy.text(en: "You are offline.", fr: "Mode hors ligne actif."),
                    tone: .warn,
                    announcesOnAppear: false
                )
                KToast(
                    message: KitGalleryCopy.text(en: "Update failed.", fr: "Échec de la mise à jour."),
                    tone: .error,
                    announcesOnAppear: false
                )

                KButton(
                    Text(verbatim: KitGalleryCopy.text(
                        en: showsLiveToast ? "Hide live toast" : "Show live toast",
                        fr: showsLiveToast ? "Masquer la notification" : "Afficher une notification"
                    )),
                    variant: .secondary,
                    fullWidth: true
                ) {
                    let animation: Animation = KoderaMotion.snappy(reduceMotion: reduceMotion)
                        ?? .easeInOut(duration: KoderaTokens.Duration.fast)
                    withAnimation(animation) {
                        showsLiveToast.toggle()
                    }
                }

                KSkeleton(height: KoderaTokens.Space.s5)

                KButton(
                    Text(verbatim: KitGalleryCopy.text(en: "Open sheet preview", fr: "Ouvrir l'aperçu de feuille")),
                    variant: .secondary,
                    fullWidth: true
                ) {
                    showsSheet = true
                }

                KEmptyState(
                    icon: .chat,
                    title: Text(verbatim: KitGalleryCopy.text(en: "No messages yet", fr: "Aucun message pour le moment")),
                    message: Text(verbatim: KitGalleryCopy.text(
                        en: "Start the conversation with your team.",
                        fr: "Commencez la discussion avec votre équipe."
                    )),
                    actionLabel: Text(verbatim: KitGalleryCopy.text(en: "Write a message", fr: "Écrire un message")),
                    onAction: {}
                )
            }
        }
    }

    private func listsAndSettingsSection() -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            KSectionHeader(
                KitGalleryCopy.text(en: "Channels", fr: "Salons"),
                isCollapsed: collapsedSection,
                onToggle: { collapsedSection.toggle() },
                trailingIcon: .add,
                trailingAccessibilityLabel: Text(verbatim: KitGalleryCopy.text(en: "Add channel", fr: "Ajouter un salon")),
                onTrailingAction: {}
            )

            if !collapsedSection {
                VStack(spacing: KoderaTokens.Space.s1) {
                    KChannelRow(
                        title: KitGalleryCopy.text(en: "Around me", fr: "Autour de moi"),
                        subtitle: KitGalleryCopy.text(en: "3 people nearby", fr: "3 personnes à proximité"),
                        kind: .aroundMe,
                        action: {}
                    )
                    KChannelRow(title: "general", kind: .text, action: {})
                    KChannelRow(
                        title: KitGalleryCopy.text(en: "announcements", fr: "annonces"),
                        kind: .readOnly,
                        isUnread: true,
                        action: {}
                    )
                    KChannelRow(title: "incidents", kind: .privateText, mentionCount: 5, isSelected: true, action: {})
                    KChannelRow(
                        title: KitGalleryCopy.text(en: "random", fr: "bruit"),
                        kind: .text,
                        isUnread: true,
                        isMuted: true,
                        action: {}
                    )
                    KChannelRow(
                        title: KitGalleryCopy.text(en: "Daily coffee", fr: "Café quotidien"),
                        kind: .voice,
                        isVoiceSoon: true,
                        trailingBadgeText: KitGalleryCopy.text(en: "Soon", fr: "Bientôt"),
                        action: {}
                    )
                }
            }

            KListGroup(
                header: KitGalleryCopy.text(en: "Settings", fr: "Paramètres"),
                footer: KitGalleryCopy.text(
                    en: "Preferences saved on this device.",
                    fr: "Préférences enregistrées sur cet appareil."
                )
            ) {
                KSettingsRow(
                    title: KitGalleryCopy.text(en: "Appearance", fr: "Apparence"),
                    value: themeLabel(for: selectedTheme),
                    icon: .settings,
                    accessory: .chevron,
                    action: {}
                )
                KListDivider(insetLeading: KoderaTokens.Space.s4 + KoderaTokens.Mobile.Icon.xl + KoderaTokens.Space.s3)
                KSettingsRow(
                    title: KitGalleryCopy.text(en: "Notifications", fr: "Notifications"),
                    icon: .chat,
                    accessory: .badge(3),
                    action: {}
                )
                KListDivider()
                KSettingsRow(
                    title: KitGalleryCopy.text(en: "Disabled option", fr: "Option désactivée"),
                    icon: .info,
                    accessory: .badge(1),
                    isEnabled: false,
                    action: {}
                )
                KListDivider()
                KSettingsRow(
                    title: KitGalleryCopy.text(en: "Sign out", fr: "Se déconnecter"),
                    icon: .trash,
                    role: .destructive,
                    action: {}
                )
            }
        }
    }

    private func themeLabel(for theme: KoderaTokens.Theme) -> String {
        switch theme {
        case .dark: KitGalleryCopy.text(en: "Dark", fr: "Sombre")
        case .black: KitGalleryCopy.text(en: "OLED Black", fr: "Noir OLED")
        case .light: KitGalleryCopy.text(en: "Light", fr: "Clair")
        case .ciel: "Ciel"
        case .cielNuit: "Ciel Nuit"
        }
    }
}
#endif
