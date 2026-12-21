import Foundation
import Network
import Combine

/// Watches the active network path. "Wi-Fi Cache only" requires Wi-Fi or
/// wired Ethernet, mirroring the Android/Windows behavior of skipping
/// mobile data. Nothing is assumed before the first NWPathMonitor update:
/// the flags stay false (and `isKnown` false) until a real path arrives.
/// The app creates this at launch, so a crawl started later already sees
/// the real path state instead of "unknown" (A2-03).
final class NetworkMonitor: ObservableObject {
    static let shared = NetworkMonitor()

    /// True once NWPathMonitor has delivered its first path.
    @Published private(set) var isKnown = false
    @Published private(set) var isOnline = false
    @Published private(set) var isWifiOrWired = false

    private let monitor = NWPathMonitor()
    private let queue = DispatchQueue(label: "ph.sti.elmscache.network")
    /// Guards the snapshot below. The `@Published` flags are only written on
    /// the main thread (for SwiftUI); the crawler's worker threads read the
    /// locked snapshot instead (A2-10).
    private let lock = NSLock()
    private var knownSnapshot = false
    private var onlineSnapshot = false
    private var wifiSnapshot = false

    private init() {
        monitor.pathUpdateHandler = { [weak self] path in
            self?.apply(path)
        }
        monitor.start(queue: queue)
    }

    /// Lock-protected copy of the path flags for background threads.
    var snapshot: (known: Bool, online: Bool, wifiOrWired: Bool) {
        lock.lock()
        defer { lock.unlock() }
        return (knownSnapshot, onlineSnapshot, wifiSnapshot)
    }

    var isOnlineNow: Bool { snapshot.online }

    var isWifiOrWiredNow: Bool { snapshot.wifiOrWired }

    private func apply(_ path: NWPath) {
        let online = path.status == .satisfied
        let wifi = path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet)
        lock.lock()
        knownSnapshot = true
        onlineSnapshot = online
        wifiSnapshot = wifi
        lock.unlock()
        let update = { [weak self] in
            guard let self = self else { return }
            self.isKnown = true
            self.isOnline = online
            self.isWifiOrWired = wifi
        }
        if Thread.isMainThread {
            update()
        } else {
            DispatchQueue.main.async(execute: update)
        }
    }
}
