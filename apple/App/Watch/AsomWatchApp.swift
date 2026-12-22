import SwiftUI

@main
struct AsomWatchApp: App {
    init() {
        HyleFonts.registerBundledFonts()
    }

    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            WatchRoot()
                .task { await ModelsController.shared.autoRunIfRequested() }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .inactive { ModelsController.shared.suspendGPU() }
        }
    }
}
