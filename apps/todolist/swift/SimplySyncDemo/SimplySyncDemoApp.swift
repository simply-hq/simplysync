import SwiftUI

@main
struct SimplySyncDemoApp: App {
    @StateObject private var model = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            if let engine = model.engine {
                if model.waitingForUnlock {
                    WaitingForUnlockView()
                } else if let refusal = model.refusal {
                    RefusedRecoveryView(model: model, refusal: refusal)
                } else if model.isRestoringOwner {
                    RestoreOwnerView(model: model)
                } else if model.needsRecoveryConfirmation {
                    RecoveryBackupView(model: model)
                } else {
                    TodoView(engine: engine, model: model)
                }
            } else {
                OnboardingView(model: model)
            }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await model.retryBootIfWaiting() } }
        }
    }
}
