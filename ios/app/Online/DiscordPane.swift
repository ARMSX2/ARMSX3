// SPDX-License-Identifier: GPL-2.0-only
// Settings' Discord pane: sign-in, the status switch and the friends who have ARMSX3 open. Names are remote input, plain Text only.

import SwiftUI

struct DiscordPane: View {
    var controller = SettingsControllerContext()
    let onBack: @MainActor () -> Bool
    @State private var model = DiscordPresence.shared
    @State private var confirmingSignOut = false

    var body: some View {
        SettingsPage {
            if model.link == .unavailable {
                SettingsMessage(heading: "Discord isn't in this build",
                                message: "This copy of ARMSX3 was built without Discord's SDK, so it can't show your game on Discord.")
            } else if model.link == .signedOut || model.link == .signingIn {
                signInCard
            } else {
                accountCard
                statusCard
                friendsCard
            }
        }
        .navigationTitle(SettingsPane.discord.title)
        .navigationBarTitleDisplayMode(.inline)
        .controllerAccessibilityNavigation(controllerInput: controller.input,
                                           scopeKey: "settings.pane.discord",
                                           onBack: onBack,
                                           onPreviousTab: controller.onPreviousTab,
                                           onNextTab: controller.onNextTab, onBoundary: controller.onBoundary,
                                           preferredInitialFocusLabel: model.link == .signedOut ? "settings.discord.signin" : "settings.discord.showgame")
        .controllerPrompt(String(localized: "Sign out of Discord?"), isPresented: $confirmingSignOut,
                          message: String(localized: "Your status stops showing ARMSX3, and you'll need to sign in again to bring it back."),
                          actions: [ControllerPrompt.Action(title: String(localized: "Sign Out"), run: { model.signOut() }),
                                    .cancel])
        .onChange(of: model.link) { _, link in
            if link == .connected { AccessibilityNotification.Announcement(String(localized: "Signed in to Discord.")).post() }
        }
        .onChange(of: model.notice) { _, notice in
            if let notice { AccessibilityNotification.Announcement(notice).post() }
        }
    }

    private var signInCard: some View {
        OverlaySectionCard(title: String(localized: "Sign In")) {
            rpcnCaption(String(localized: "Show your Discord friends what you're playing. ARMSX3 opens the Discord app, or the browser if it isn't installed."))
            Button { model.signIn() } label: { Text("Sign In with Discord").frame(maxWidth: .infinity) }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(model.link == .signingIn)
                .padding(.top, 8)
                .controllerAccessibilityActionTarget(id: "settings.discord.signin", label: String(localized: "Sign In with Discord"),
                                                     action: { model.signIn() })
            if model.link == .signingIn {
                HStack(spacing: 4) {
                    ProgressView().controlSize(.small).accessibilityHidden(true)
                    Text("Waiting for Discord…")
                }
                .font(.subheadline)
                .foregroundStyle(OverlayTheme.textSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
            } else if let notice = model.notice {
                rpcnCaption(notice)
            }
        }
    }

    private var accountCard: some View {
        OverlaySectionCard(title: String(localized: "Account")) {
            HStack(spacing: OverlayTheme.rowIconSpacing) {
                DiscordAvatar(url: model.account?.avatarURL, size: 48)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: model.account?.name ?? String(localized: "Discord"))
                        .foregroundStyle(OverlayTheme.textPrimary)
                    HStack(spacing: 4) {
                        if model.link == .connecting {
                            ProgressView().controlSize(.small).accessibilityHidden(true)
                        }
                        Text(model.link == .connected ? String(localized: "Connected") : String(localized: "Connecting…"))
                    }
                    .font(.subheadline)
                    .foregroundStyle(OverlayTheme.textSecondary)
                }
                Spacer(minLength: 0)
            }
            .accessibilityElement(children: .combine)
            OverlayActionRow(controllerNavigationID: "settings.discord.signout", label: "Sign Out", systemImage: nil) {
                confirmingSignOut = true
            }
        }
    }

    private var statusCard: some View {
        OverlaySectionCard(title: String(localized: "Status")) {
            Toggle(isOn: $model.showGame) { Text("Show the Game in My Status").foregroundStyle(OverlayTheme.textPrimary) }
                .frame(minHeight: 44)
                .controllerAccessibilityActionTarget(id: "settings.discord.showgame", label: String(localized: "Show the Game in My Status"),
                                                     activationFeedback: .toggle(isOn: !model.showGame),
                                                     action: { model.showGame.toggle() })
            rpcnCaption(String(localized: "When this is off, the member list says Playing ARMSX3 instead of the game. Your status clears while ARMSX3 is in the background."))
        }
    }

    private var friendsCard: some View {
        OverlaySectionCard(title: String(localized: "Friends in ARMSX3")) {
            // Two friends can share a name and a default avatar, so rows are keyed by position.
            ForEach(Array(model.friends.enumerated()), id: \.offset) { _, friend in
                HStack(spacing: OverlayTheme.rowIconSpacing) {
                    DiscordAvatar(url: friend.avatarURL, size: 32)
                        .accessibilityHidden(true)
                    Text(verbatim: friend.name)
                        .foregroundStyle(OverlayTheme.textPrimary)
                        .lineLimit(1)
                        .layoutPriority(1)
                    Spacer(minLength: 8)
                    Text(verbatim: friend.inLibrary ? String(localized: "In the library") : friend.game)
                        .font(.subheadline)
                        .foregroundStyle(OverlayTheme.textSecondary)
                        .lineLimit(1)
                }
                .frame(minHeight: 44)
                .accessibilityElement(children: .combine)
            }
            if model.friends.isEmpty {
                rpcnCaption(model.link == .connected
                            ? String(localized: "None of your Discord friends have ARMSX3 open right now.")
                            : String(localized: "Friends show here once ARMSX3 is connected to Discord."))
            }
        }
    }
}

// A Discord avatar from its CDN, a plain circle until it loads.
private struct DiscordAvatar: View {
    let url: String?
    let size: CGFloat

    var body: some View {
        AsyncImage(url: url.flatMap(URL.init(string:))) { image in
            image.resizable().scaledToFill()
        } placeholder: {
            Circle().fill(OverlayTheme.textSecondary.opacity(0.25))
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
    }
}
