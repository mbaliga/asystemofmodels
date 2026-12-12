import Foundation
import AsomModels
import os
#if canImport(UIKit) && !os(watchOS)
import UIKit
#endif

/// Builds the AsomModels DeviceProfile for this device (S2 fit). Unverified until the first hosted run.
///  iPhone -> phone / ios, iPad -> tablet / ipados, Apple Watch -> watch / watchos.
/// RAM: ProcessInfo.physicalMemory (a simulator reports the Mac's RAM, which is why simulator evidence is labelled SIMULATOR).
/// availableAppBytes: os_proc_available_memory() (the per-app jetsam headroom); 0 or unavailable means nil.
/// Storage: volumeAvailableCapacityForImportantUsage of the model directory's volume.
enum DeviceProbe {
    @MainActor
    static func profile(modelsRoot: URL) -> DeviceProfile {
        #if os(watchOS)
        let deviceClass = "watch"
        let osName = "watchos"
        #else
        let isPad = UIDevice.current.userInterfaceIdiom == .pad
        let deviceClass = isPad ? "tablet" : "phone"
        let osName = isPad ? "ipados" : "ios"
        #endif
        #if arch(arm64_32)
        let arch = "arm64_32"
        #elseif arch(arm64)
        let arch = "arm64"
        #else
        let arch = "x86_64"
        #endif
        let app = Int64(os_proc_available_memory())
        return DeviceProfile(
            deviceClass: deviceClass,
            os: osName,
            arch: arch,
            totalRamBytes: Int64(clamping: ProcessInfo.processInfo.physicalMemory),
            freeStorageBytes: StorageProbe.freeBytes(at: modelsRoot),
            availableAppBytes: app > 0 ? app : nil
        )
    }

    /// Short human line for the Models screen.
    static func summary(_ p: DeviceProfile) -> String {
        let ram = ByteCountFormatter.string(fromByteCount: p.totalRamBytes, countStyle: .memory)
        let free = ByteCountFormatter.string(fromByteCount: p.freeStorageBytes, countStyle: .file)
        let app = p.availableAppBytes.map { ", app limit \(ByteCountFormatter.string(fromByteCount: $0, countStyle: .memory))" } ?? ""
        return "\(p.deviceClass) / \(p.os) / \(p.arch), \(ram) RAM\(app), \(free) free"
    }
}
