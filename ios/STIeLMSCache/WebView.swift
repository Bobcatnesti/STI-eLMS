import SwiftUI
import WebKit

/// WKWebView wrapper: keeps the session, the HTTP cache and the Entra ID
/// login redirects inside the app; external links open in Safari.
struct WebView: UIViewRepresentable {
    let url: URL
    var cacheFirst: Bool = false

    func makeCoordinator() -> Coordinator {
        Coordinator(cacheFirst: cacheFirst)
    }

    func makeUIView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default() // persistent cookies/storage
        configuration.defaultWebpagePreferences.allowsContentJavaScript = true
        // Serve the mobile layout: less markup, fewer images, less data.
        configuration.defaultWebpagePreferences.preferredContentMode = .mobile

        let webView = WKWebView(frame: .zero, configuration: configuration)
        webView.navigationDelegate = context.coordinator
        webView.uiDelegate = context.coordinator
        webView.allowsBackForwardNavigationGestures = true
        webView.allowsLinkPreview = false
        webView.load(context.coordinator.request(for: url))
        return webView
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {
        guard context.coordinator.cacheFirst != cacheFirst else { return }
        context.coordinator.cacheFirst = cacheFirst
        uiView.load(context.coordinator.request(for: uiView.url ?? url))
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        var cacheFirst: Bool

        init(cacheFirst: Bool) {
            self.cacheFirst = cacheFirst
        }

        func request(for url: URL) -> URLRequest {
            var request = URLRequest(url: url)
            request.cachePolicy = cacheFirst ? .returnCacheDataElseLoad : .useProtocolCachePolicy
            return request
        }

        private static let internalHostSuffixes = [
            "sti.edu", "neolms.com",
            "microsoftonline.com", "microsoftonline-p.com", "microsoft.com",
            "live.com", "office.com", "msauth.net", "msftauth.net", "windows.net"
        ]

        private static func isInternal(_ url: URL?) -> Bool {
            guard let host = url?.host?.lowercased() else { return true }
            return internalHostSuffixes.contains { suffix in
                host == suffix || host.hasSuffix("." + suffix)
            }
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            if let url = navigationAction.request.url, !Self.isInternal(url) {
                UIApplication.shared.open(url)
                decisionHandler(.cancel)
                return
            }
            decisionHandler(.allow)
        }

        // target="_blank" links (e.g. parts of the Microsoft login) load in
        // the same web view so the session stays in one cookie jar.
        func webView(
            _ webView: WKWebView,
            createWebViewWith configuration: WKWebViewConfiguration,
            for navigationAction: WKNavigationAction,
            windowFeatures: WKWindowFeatures
        ) -> WKWebView? {
            if let url = navigationAction.request.url {
                webView.load(URLRequest(url: url))
            }
            return nil
        }
    }
}
