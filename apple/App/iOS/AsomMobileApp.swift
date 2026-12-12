import SwiftUI
import UIKit

@main
struct AsomMobileApp: App {
    init() {
        HyleFonts.registerBundledFonts()
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .preferredColorScheme(.dark)
                // A GPU-loaded model must not keep the GPU while the app is not frontmost (iOS kills such apps).
                .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in
                    ModelsController.shared.suspendGPU()
                }
                .task { await ModelsController.shared.autoRunIfRequested() }
        }
    }
}
