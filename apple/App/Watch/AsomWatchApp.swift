import SwiftUI

@main
struct AsomWatchApp: App {
    init() {
        HyleFonts.registerBundledFonts()
    }

    var body: some Scene {
        WindowGroup {
            WatchRoot()
        }
    }
}
