import SwiftUI

@main
struct AsomMobileApp: App {
    init() {
        HyleFonts.registerBundledFonts()
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .preferredColorScheme(.dark)
        }
    }
}
