import SwiftUI
import UIKit

private struct KAccessibilityAnnouncementKey: EnvironmentKey {
    static let defaultValue: @MainActor (Any) -> Void = { text in
        UIAccessibility.post(notification: .announcement, argument: text)
    }
}

extension EnvironmentValues {
    var postAccessibilityAnnouncement: @MainActor (Any) -> Void {
        get { self[KAccessibilityAnnouncementKey.self] }
        set { self[KAccessibilityAnnouncementKey.self] = newValue }
    }
}
