import Foundation
#if canImport(UIKit) && !os(watchOS)
import UIKit
#endif

/// A few seconds of grace after the user leaves the app mid-download (iOS only).
///
/// This is NOT a background transfer. UIApplication.beginBackgroundTask buys a short window (typically seconds to
/// about 30 s). When it expires the transfer is cancelled, the .part file is kept, and the download resumes by Range
/// when the user comes back. That is the honest cost of the foreground design (D-S2-6). watchOS and Linux: no grace.
enum BackgroundGrace {
    #if canImport(UIKit) && !os(watchOS)
    private final class Box: @unchecked Sendable {
        var id: UIBackgroundTaskIdentifier = .invalid
    }

    static func run<T>(name: String, onExpire: @escaping @Sendable () -> Void, _ body: () async -> T) async -> T {
        let box = Box()
        await MainActor.run {
            box.id = UIApplication.shared.beginBackgroundTask(withName: name) {
                onExpire()
                let id = box.id
                box.id = .invalid
                if id != .invalid { UIApplication.shared.endBackgroundTask(id) }
            }
        }
        let result = await body()
        await MainActor.run {
            let id = box.id
            box.id = .invalid
            if id != .invalid { UIApplication.shared.endBackgroundTask(id) }
        }
        return result
    }
    #else
    static func run<T>(name: String, onExpire: @escaping @Sendable () -> Void, _ body: () async -> T) async -> T {
        await body()
    }
    #endif
}
