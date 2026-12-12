import Foundation

/// The one sign-in sheet a backend has open, with the presentation it belongs to. Every cancellation path of
/// a presentation (a sibling's `403`, the watchdog, a sign-out, a cancelled task) names that presentation's
/// own ID: one that runs late, once its sheet is done and another presentation opened a sheet on the same
/// backend, reaches nothing.
@MainActor
final class MatrixSsoSheetSlot<Sheet: AnyObject> {
    private var sheet: Sheet?
    private var presentationId: UUID?

    init() {}

    /// A sheet is open: no other presentation starts on this backend meanwhile.
    var isOccupied: Bool { sheet != nil }

    func open(_ sheet: Sheet, id: UUID) {
        self.sheet = sheet
        presentationId = id
    }

    /// Presentation `id`'s sheet, while it still holds the slot; `nil` once it closed or another one opened.
    func sheet(for id: UUID) -> Sheet? {
        presentationId == id ? sheet : nil
    }

    /// Presentation `id` is done. A later presentation's sheet is never cleared by it.
    func close(id: UUID) {
        guard presentationId == id else { return }
        sheet = nil
        presentationId = nil
    }
}
