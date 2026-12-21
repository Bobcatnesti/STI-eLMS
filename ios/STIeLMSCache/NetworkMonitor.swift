import Foundation
import Network
import Combine

/// Watches the active network path. "Wi-Fi Cache only" requires Wi-Fi or
/// wired Ethernet, mirroring the Android/Windows behavior of skipping
/// mobile data. Nothing is assumed before the first NWPathMonitor update:
/// the flags stay false (and `isKnown` false) until a real path arrives.
final class NetworkMonitor: ObservableObject {
    static let shared = NetworkMonitor()

    /// True once NWPathMonitor has delivered its first path.
    @Published private(set) var isKnown = false
    @Published private(set) var isOnline = false
    @Published private(set) var isWifiOrWired = false

    private let monitor = NWPathMonitor()
    private let queue = DispatchQueue(label: "ph.sti.elmscache.network")

    private init() {
        monitor.pathUpdateHandler = { [weak self] path in
            self?.apply(path)
        }
        monitor.start(queue: queue)
    }

    private func apply(_ path: NWPath) {
        let online = path.status == .satisfied
        let wifi = path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet)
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
