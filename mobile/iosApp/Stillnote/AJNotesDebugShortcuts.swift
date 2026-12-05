#if DEBUG
import AppIntents

/// Basic Siri / Shortcuts action, independent of Apple Intelligence.
/// Opens the application without reading notes or modifying the active draft.
struct OpenAJNotesIntent: AppIntent {
    static let title: LocalizedStringResource = "Open AJ Notes"
    static let description = IntentDescription("Open AJ Notes on this device.")
    static let openAppWhenRun = true
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication

    @MainActor
    func perform() async throws -> some IntentResult {
        .result()
    }
}

struct AJNotesDebugShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: OpenAJNotesIntent(),
            phrases: [
                "Open \(.applicationName)",
                "\(.applicationName) 열어 줘"
            ],
            shortTitle: "Open AJ Notes",
            systemImageName: "note.text"
        )
    }
}
#endif
