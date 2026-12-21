import Foundation
import Network
import Combine

/// Watches the active network path. "Wi-Fi Cache only" requires Wi-Fi or
/// wired Ethernet, mirroring the Android/Windows behavior of skipping
/// mobile data. Values start optimistic and are replaced by the first
/// NWPathMonitor update.
final class NetworkMonitor: ObservableObject {
    static let shared = NetworkMonitor()

    @Published private(set) var isOnline = true
    @Published private(set) var isWifiOrWired = true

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
        if Thread.isMainThread {
            isOnline = online
            isWifiOrWired = wifi
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.isOnline = online
                self?.isWifiOrWired = wifi
            }
        }
    }
}
