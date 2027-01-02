import SwiftUI
import WebKit
import UIKit

/// Owns the WKWebView so the SwiftUI layer (and the menu) can drive it.
/// Main-actor isolated: every member touches WebKit or SwiftUI state.
/// WebKit delivers its delegate callbacks on the main thread; under Swift
/// 5.9 witnessing the nonisolated delegate protocols from a main-actor
/// class is a warning (an error under Swift 6).
@MainActor
final class WebController: NSObject, ObservableObject {
    nonisolated static let homeURL = URL(string: "https://elms.sti.edu/")!
    nonisolated static let fallbackUserAgent =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 15_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"

    let webView: WKWebView

    @Published var currentURL: URL?
    @Published var isOffline = false
    /// Set when another eLMS account signs in on this install; the view shows
    /// it once and clears it.
    @Published var accountNotice: String?
    /// Transient download message shown by ContentView's status capsule.
    @Published var downloadStatus = ""

    private(set) var userAgent = ""

    private let configuration: WKWebViewConfiguration
    private var cacheFirst = Settings.cacheFirst
    private var dataSaver = Settings.dataSaver
    private var imageBlockRule: WKContentRuleList?
    private var ruleAttached = false
    private var isCompilingRule = false
    private var lastRequestedURL: URL?
    private var lastRemoteURL: URL?
    /// Last page theme applied to the chrome ("dark"/"light"), so unchanged
    /// pages don't touch the window.
    private var lastPageTheme: String?
    /// Consecutive WebContent process crashes; reset when a page finishes.
    private var webProcessTerminations = 0

    // Persistent data store, mobile layout, theme-watcher script injection.
    override init() {
        configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .default() // persistent cookies/storage
        configuration.defaultWebpagePreferences.allowsContentJavaScript = true
        // Serve the mobile layout: less markup, fewer images, less data.
        configuration.defaultWebpagePreferences.preferredContentMode = .mobile
        // eLMS toggles its theme with JavaScript (the toggle is a
        // javascript:void(0) link), so no navigation fires: a document-start
        // watcher messages DOM-driven theme changes; the didFinish probe
        // stays as the fallback.
        // The user content controller retains the handler; the handler holds
        // the controller weakly (see ThemeMessageHandler), so no cycle.
        let themeHandler = ThemeMessageHandler()
        configuration.userContentController.addUserScript(WKUserScript(
            source: WebController.themeWatcherScript,
            injectionTime: .atDocumentStart,
            forMainFrameOnly: true))
        configuration.userContentController.add(themeHandler, name: WebController.themeHandlerName)
        // WKWebView ships with the OS (WebKit.framework): there is no engine
        // to install or update from the app, and creation cannot fail. The
        // one engine failure that can happen at runtime is the WebContent
        // process crashing - see webViewWebContentProcessDidTerminate.
        webView = WKWebView(frame: .zero, configuration: configuration)
        super.init()

        themeHandler.controller = self
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.allowsLinkPreview = false
        webView.load(request(for: Self.homeURL))

        // The crawler sends the same UA as the web view.
        webView.evaluateJavaScript("navigator.userAgent") { [weak self] value, _ in
            if let agent = value as? String {
                self?.userAgent = agent
            }
        }
        if dataSaver {
            applyDataSaver()
        }
    }

    /// URL to seed a crawl from. After an offline preview the web view shows a
    /// file:// URL, which the crawler rejects, so fall back to the last real
    /// STI page instead of silently caching 0 pages. Login hosts are skipped
    /// for the same reason (the crawler only accepts sti.edu).
    var seedURL: URL? {
        if let url = webView.url, Self.isSTIURL(url) {
            return url
        }
        return lastRemoteURL
    }

    // MARK: - Navigation

    func request(for url: URL) -> URLRequest {
        request(for: URLRequest(url: url))
    }

    /// Same cache policy for a request that is loaded as-is: a popup keeps
    /// its method, headers and body (a form popup may be a POST).
    func request(for request: URLRequest) -> URLRequest {
        var request = request
        request.cachePolicy = cacheFirst ? .returnCacheDataElseLoad : .useProtocolCachePolicy
        return request
    }

    func reload() {
        let retry = isOffline
        isOffline = false
        // Retry from the offline panel targets the page that failed, not the
        // page still shown behind it. Refresh reloads what is shown; a
        // file:// offline preview falls back to the last real request.
        let shown = webView.url
        if !retry, let shown = shown, !shown.isFileURL {
            webView.reload()
        } else if let url = lastRequestedURL, !url.isFileURL {
            webView.load(request(for: url))
        } else if let shown = shown, !shown.isFileURL {
            webView.reload()
        } else {
            webView.load(request(for: Self.homeURL))
        }
    }

    // MARK: - External links

    /// Hands a link to the system opener. When no installed app handles it,
    /// the user chooses what happens next: copy it, or load it in the
    /// embedded view.
    private func openExternally(_ url: URL) {
        UIApplication.shared.open(url, options: [:]) { [weak self] opened in
            guard !opened else { return }
            Task { @MainActor in
                self?.presentOpenFailureAlert(for: url)
            }
        }
    }

    /// No installed app can open the link. The embedded fallback only runs
    /// when the user picks it: an external link is never redirected into the
    /// app silently.
    private func presentOpenFailureAlert(for url: URL) {
        let alert = UIAlertController(
            title: "Can't open link",
            message: "No app is available to open \(url.absoluteString)",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Copy Link", style: .default) { _ in
            Task { @MainActor in
                UIPasteboard.general.string = url.absoluteString
            }
        })
        if Self.isWebURL(url) {
            alert.addAction(UIAlertAction(title: "Open in App", style: .default) { [weak self] _ in
                Task { @MainActor in
                    self?.loadInApp(url)
                }
            })
        }
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        presentAlert(alert)
    }

    /// Loads a link in the web view after the user chose the fallback; the
    /// one-shot allowance lets it past the external-link check.
    private func loadInApp(_ url: URL) {
        InAppNavigation.allow(url)
        webView.load(request(for: url))
    }

    /// Presents an alert from the view controller currently showing the page
    /// (sheets and other alerts included).
    private func presentAlert(_ alert: UIAlertController) {
        guard var presenter = webView.window?.rootViewController else {
            DebugLog.w("cannot present alert: no view controller")
            return
        }
        while let presented = presenter.presentedViewController {
            presenter = presented
        }
        presenter.present(alert, animated: true)
    }

    // MARK: - Page theme

    /// Message handler the injected theme watcher posts to.
    nonisolated static let themeHandlerName = "stielmsTheme"

    /// Keeps the document scrollbars in the page theme's colors (the same CSS
    /// as the Windows app). Expects a `theme` variable in scope. macOS shows
    /// scrollbars permanently, so it matters there; iOS overlays them, so it
    /// is harmless.
    private nonisolated static let scrollbarScript =
        "var id='stielms-scrollbar',s=document.getElementById(id);"
        + "if(theme==='dark'){"
        + "if(!s){s=document.createElement('style');s.id=id;(document.head||document.documentElement).appendChild(s);}"
        + "var css='::-webkit-scrollbar{width:12px!important;height:12px!important}'"
        + "+'::-webkit-scrollbar-track{background:#0f0f11!important}'"
        + "+'::-webkit-scrollbar-thumb{background:#3c3c42!important;border-radius:6px;border:2px solid #0f0f11!important}'"
        + "+'::-webkit-scrollbar-thumb:hover{background:#55555c!important}'"
        + "+'::-webkit-scrollbar-corner{background:#0f0f11!important}';"
        + "if(s.textContent!==css)s.textContent=css;"
        + "}else if(s){s.parentNode.removeChild(s);}"

    /// Effective background luminance of `el`, as `lumOf(el)` in the scripts
    /// below: every ancestor background is composited over its parent,
    /// starting from the white page canvas. A transparent body therefore
    /// reads as light instead of black, and does not force dark chrome.
    private nonisolated static let backgroundLuminanceScript =
        "function lumOf(el){var r=255,g=255,b=255,layers=[];"
        + "for(var n=el;n;n=n.parentElement){"
        + "var m=getComputedStyle(n).backgroundColor.match(/[\\d.]+/g);if(!m)continue;"
        + "var a=m.length>3?+m[3]:1;if(a<=0)continue;"
        + "layers.push([+m[0],+m[1],+m[2],a]);if(a>=1)break;}"
        + "while(layers.length){var l=layers.pop();"
        + "r=l[0]*l[3]+r*(1-l[3]);g=l[1]*l[3]+g*(1-l[3]);b=l[2]*l[3]+b*(1-l[3]);}"
        + "return (0.299*r+0.587*g+0.114*b)/255;}"

    /// Background luminance of the loaded page: "dark" or "light". The app
    /// chrome follows it so the status bar and overlays match the eLMS page.
    /// Also keeps the scrollbars themed (the didFinish fallback probe).
    nonisolated static let pageThemeScript =
        "(function(){\(backgroundLuminanceScript)"
        + "var el=document.body||document.documentElement;var theme=lumOf(el)<0.5?'dark':'light';"
        + scrollbarScript
        + "return theme;})()"

    /// Runs at document start in the main frame. The eLMS theme toggle is a
    /// javascript:void(0) link, so no navigation fires: a MutationObserver on
    /// document (documentElement can still be null here) debounces DOM
    /// changes, recomputes the luminance and messages the host only when the
    /// result changed.
    nonisolated static let themeWatcherScript =
        "(function(){if(window.__stielmsThemeWatch)return;window.__stielmsThemeWatch=true;"
        + "var last=null,pending=false;"
        + backgroundLuminanceScript
        + "function check(){pending=false;"
        + "var el=document.body||document.documentElement;if(!el)return;"
        + "var theme=lumOf(el)<0.5?'dark':'light';"
        + scrollbarScript
        + "if(theme!==last){last=theme;"
        + "try{window.webkit.messageHandlers.\(themeHandlerName).postMessage(theme);}catch(e){}}}"
        + "function schedule(){if(pending)return;pending=true;setTimeout(check,150);}"
        + "try{new MutationObserver(schedule).observe(document,{subtree:true,childList:true,attributes:true,characterData:true});}catch(e){}"
        + "if(document.readyState==='loading'){document.addEventListener('DOMContentLoaded',schedule);}else{schedule();}"
        + "})()"

    /// Re-evaluates the page theme after a finished main-frame navigation.
    private func updatePageTheme(_ webView: WKWebView) {
        webView.evaluateJavaScript(Self.pageThemeScript) { [weak self] value, error in
            guard error == nil, let theme = value as? String else { return }
            // The completion runs on the main thread but is not main-actor
            // isolated: hop back before touching the window.
            Task { @MainActor in
                self?.applyPageTheme(theme)
            }
        }
    }

    /// Sets the window and view controller style; the status bar follows the
    /// window's effective style while preferredStatusBarStyle stays default.
    /// fileprivate: the message handler proxy in this file calls it too.
    fileprivate func applyPageTheme(_ theme: String) {
        guard let window = webView.window, theme != lastPageTheme else { return }
        lastPageTheme = theme
        let style: UIUserInterfaceStyle = theme == "dark" ? .dark : .light
        window.overrideUserInterfaceStyle = style
        window.rootViewController?.overrideUserInterfaceStyle = style
        window.rootViewController?.setNeedsStatusBarAppearanceUpdate()
    }

    // MARK: - Settings

    func setCacheFirst(_ value: Bool) {
        guard cacheFirst != value else { return }
        cacheFirst = value
        Settings.cacheFirst = value
        if let url = webView.url, url.scheme == "http" || url.scheme == "https" {
            webView.load(request(for: url))
        }
    }

    func setDataSaver(_ value: Bool) {
        guard dataSaver != value else { return }
        dataSaver = value
        Settings.dataSaver = value
        applyDataSaver()
        webView.reload()
    }

    /// Data saver blocks images with a content rule list (the only public
    /// WKWebView hook for this).
    private func applyDataSaver() {
        let controller = configuration.userContentController
        if dataSaver {
            if ruleAttached { return }
            if let rule = imageBlockRule {
                controller.add(rule)
                ruleAttached = true
            } else if !isCompilingRule {
                isCompilingRule = true
                let json = "[{\"trigger\":{\"url-filter\":\".*\",\"resource-type\":[\"image\"]},\"action\":{\"type\":\"block\"}}]"
                WKContentRuleListStore.default().compileContentRuleList(
                    forIdentifier: "data-saver-images",
                    encodedContentRuleList: json
                ) { [weak self] list, error in
                    DispatchQueue.main.async {
                        guard let self = self else { return }
                        self.isCompilingRule = false
                        if let list = list {
                            self.imageBlockRule = list
                            if self.dataSaver && !self.ruleAttached {
                                self.configuration.userContentController.add(list)
                                self.ruleAttached = true
                                self.webView.reload()
                            }
                        } else if let error = error {
                            DebugLog.w("data saver rule failed: \(error.localizedDescription)")
                        }
                    }
                }
            }
        } else if ruleAttached, let rule = imageBlockRule {
            controller.remove(rule)
            ruleAttached = false
        }
    }

    // MARK: - Session check

    /// eLMS shows a "log in" link on the anonymous portal; no link means a
    /// session is present.
    static let loginCheckScript =
        "document.querySelector('a[href=\"/log_in/form\"]') ? 'loggedout' : 'loggedin'"

    /// eLMS user id found in dashboard markup (same pattern as Android/Windows).
    static let userIdScript =
        "(function(){var m=document.documentElement.innerHTML.match(/\\/user\\/(?:show|information|enrolled|completed)\\/(\\d+)/);return m?m[1]:''})()"

    /// Another account on this install? The old account's entries are
    /// demoted, not wiped: they stay readable until eviction replaces them
    /// with the new account's pages.
    private func checkAccount(_ webView: WKWebView) {
        webView.evaluateJavaScript(Self.userIdScript) { [weak self] value, error in
            if let error = error {
                DebugLog.w("user id check failed: \(error.localizedDescription)")
                return
            }
            guard let self = self, let id = value as? String, !id.isEmpty else { return }
            let last = Settings.lastUserId
            guard !last.isEmpty, last != id else {
                Settings.lastUserId = id
                return
            }
            self.accountNotice = "New account - old cached pages will be replaced"
            // Rewriting the index is disk I/O: keep it off the main thread
            // (A2-11). The id is stored after the demotion so an interrupted
            // run repeats on the next dashboard load instead of being lost.
            DispatchQueue.global(qos: .utility).async {
                OfflineStore.shared.demoteAll(keepClass: -1)
                DispatchQueue.main.async {
                    // WebKit's HTTP cache can still serve the old account's
                    // pages (cache-first especially): drop it like the
                    // Windows app's disk-cache clear. No reload - the
                    // dashboard already shows the new account.
                    self.clearBrowserCache(reload: false)
                    Settings.lastUserId = id
                }
            }
        }
    }

    /// Reports whether the current page looks logged out. Evaluation errors
    /// count as logged in: the crawler stops itself if the session is expired.
    func isLoggedOut(completion: @escaping (Bool) -> Void) {
        webView.evaluateJavaScript(Self.loginCheckScript) { value, error in
            if let error = error {
                DebugLog.w("login check failed: \(error.localizedDescription)")
            }
            completion(((value as? String) ?? "").contains("loggedout"))
        }
    }

    // MARK: - Cookies

    /// Builds the Cookie header for the crawler from WKHTTPCookieStore.
    func cookieHeader(for url: URL, completion: @escaping (String) -> Void) {
        WKWebsiteDataStore.default().httpCookieStore.getAllCookies { cookies in
            // Cookie matching is quick but the callback runs off the main
            // thread: hop back before touching controller state.
            DispatchQueue.main.async {
                completion(Self.cookieHeader(cookies, for: url))
            }
        }
    }

    // RFC 6265 domain/path/secure/expiry filter -> Cookie header.
    private nonisolated static func cookieHeader(_ cookies: [HTTPCookie], for url: URL) -> String {
        guard let host = url.host?.lowercased() else { return "" }
        let requestPath = url.path.isEmpty ? "/" : url.path
        let isSecure = url.scheme?.lowercased() == "https"
        let now = Date()
        let applicable = cookies.filter { cookie in
            // Host-only cookies match only their exact host; a Domain cookie
            // (leading dot) may match subdomains (C3A-03).
            guard CookieJar.domainMatches(cookie.domain, host: host) else { return false }

            // RFC 6265 path-match, shared with the crawler's CookieJar.
            guard CookieJar.pathMatches(cookie.path, requestPath: requestPath) else { return false }

            if cookie.isSecure && !isSecure { return false }
            if let expires = cookie.expiresDate, expires <= now { return false }
            return true
        }
        // Longest path first, like CookieJar.header (RFC 6265 section 5.4).
        return applicable
            .sorted { $0.path.count > $1.path.count }
            .map { "\($0.name)=\($0.value)" }
            .joined(separator: "; ")
    }

    /// Writes cookies harvested by the crawler back into WKHTTPCookieStore so
    /// the web view sees refreshed sessions too. Nonisolated so the crawler's
    /// background workers can call it; the store is touched on main.
    nonisolated static func storeCookies(_ cookies: [HTTPCookie]) {
        DispatchQueue.main.async {
            // The data store (and its cookie store) may only be touched on
            // the main thread, so look it up here, not in the caller (C3A-06).
            let store = WKWebsiteDataStore.default().httpCookieStore
            for cookie in cookies {
                store.setCookie(cookie, completionHandler: nil)
            }
        }
    }

    // MARK: - Cache

    /// WKWebView keeps its HTTP cache in WKWebsiteDataStore, not in
    /// URLCache.shared, so only the WebKit data types are removed here.
    /// `reload` is off for callers that only need the cached responses gone
    /// (an account switch), not a page refresh.
    func clearBrowserCache(reload: Bool = true) {
        let types: Set<String> = [
            WKWebsiteDataTypeDiskCache,
            WKWebsiteDataTypeMemoryCache,
            WKWebsiteDataTypeOfflineWebApplicationCache
        ]
        WKWebsiteDataStore.default().removeData(ofTypes: types, modifiedSince: .distantPast) { [weak self] in
            guard reload else { return }
            DispatchQueue.main.async {
                self?.webView.reload()
            }
        }
    }

    // MARK: - Downloads

    /// Shows a download message in ContentView's status capsule. Finished
    /// and failed messages clear themselves after a few seconds.
    func showDownloadStatus(_ message: String, sticky: Bool) {
        downloadStatus = message
        guard !sticky else { return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 4) { [weak self] in
            if self?.downloadStatus == message {
                self?.downloadStatus = ""
            }
        }
    }

    /// Documents/Downloads, visible in Files (file sharing is enabled in
    /// Info.plist). Existing files are never overwritten: "name (1).ext".
    private nonisolated static func downloadDestination(_ suggestedFilename: String,
                                                        for download: WKDownload) -> URL? {
        let manager = FileManager.default
        guard let documents = manager.urls(for: .documentDirectory, in: .userDomainMask).first else {
            return nil
        }
        let directory = documents.appendingPathComponent("Downloads", isDirectory: true)
        try? manager.createDirectory(at: directory, withIntermediateDirectories: true, attributes: nil)
        var name = (suggestedFilename as NSString).lastPathComponent
        if name.isEmpty { name = "download" }
        return DownloadDestinations.pick(for: download) { reserved in
            var candidate = directory.appendingPathComponent(name)
            let base = candidate.deletingPathExtension().lastPathComponent
            let ext = candidate.pathExtension
            var index = 1
            while manager.fileExists(atPath: candidate.path) || reserved.contains(candidate.path) {
                let numbered = ext.isEmpty ? "\(base) (\(index))" : "\(base) (\(index)).\(ext)"
                candidate = directory.appendingPathComponent(numbered)
                index += 1
            }
            return candidate
        }
    }
}

/// Forwards the injected watcher's theme messages to the controller.
/// WKUserContentController retains its script message handlers strongly, so
/// this proxy holds the controller weakly - otherwise controller -> webView ->
/// configuration -> userContentController -> proxy -> controller would leak
/// the whole web view stack.
private final class ThemeMessageHandler: NSObject, WKScriptMessageHandler {
    weak var controller: WebController?

    func userContentController(_ userContentController: WKUserContentController,
                               didReceive message: WKScriptMessage) {
        guard let theme = message.body as? String,
              theme == "dark" || theme == "light" else { return }
        let target = controller
        // The callback is on the main thread but is not main-actor isolated:
        // hop back before touching the window.
        Task { @MainActor in
            target?.applyPageTheme(theme)
        }
    }
}

extension WebController: WKNavigationDelegate {
    // WebKit delivers these callbacks on the main thread, but the protocol
    // requirements are nonisolated: the witnesses stay nonisolated and hop
    // back to the main actor for controller state (C3A-05).
    nonisolated func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        // Locally previewed offline pages.
        if url.isFileURL {
            decisionHandler(.allow)
            return
        }
        if !Self.isInternal(url) {
            // The user chose "Open in App" after the system opener failed:
            // let exactly that navigation through.
            if navigationAction.targetFrame?.isMainFrame != false, InAppNavigation.consume(url) {
                rememberRequest(url)
                decisionHandler(.allow)
                return
            }
            decisionHandler(.cancel)
            guard Self.isSafeExternalScheme(url) else {
                DebugLog.w("ignoring external uri \(url.absoluteString)")
                return
            }
            Task { @MainActor in
                self.openExternally(url)
            }
            return
        }
        if navigationAction.targetFrame?.isMainFrame != false {
            rememberRequest(url)
        }
        // A link marked for download must not navigate the web view.
        if navigationAction.shouldPerformDownload {
            decisionHandler(.download)
            return
        }
        decisionHandler(.allow)
    }

    /// Records the page the web view is about to load: reload() and the
    /// offline fallback target it. External links handed to the system opener
    /// are not recorded - they are never loaded here, and a later retry must
    /// not pull them into the app silently.
    private nonisolated func rememberRequest(_ url: URL) {
        Task { @MainActor in
            self.lastRequestedURL = url
            // Only remember real LMS pages: a login page (Entra, /log_in)
            // is not a useful crawl seed (A2-07).
            if Self.isSTIURL(url) {
                self.lastRemoteURL = url
            }
        }
    }

    nonisolated func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        // Types the web view cannot display (archives, installers, ...)
        // are downloaded instead of showing a blank page - but only when
        // they are the page itself: a subframe loading such a type must
        // not start a download.
        let isDownload = navigationResponse.isForMainFrame && !navigationResponse.canShowMIMEType
        decisionHandler(isDownload ? .download : .allow)
    }

    nonisolated func webView(_ webView: WKWebView, navigationAction: WKNavigationAction,
                 didBecome download: WKDownload) {
        download.delegate = self
    }

    nonisolated func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse,
                 didBecome download: WKDownload) {
        download.delegate = self
    }

    // Post-load: clear offline state, sync theme, track last STI URL, detect account switch.
    nonisolated func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        Task { @MainActor in
            self.isOffline = false
            self.webProcessTerminations = 0
            self.currentURL = webView.url
            self.updatePageTheme(webView)
            if let url = webView.url, Self.isSTIURL(url) {
                self.lastRemoteURL = url
                // Only the dashboard carries the signed-in user's id.
                if url.absoluteString.contains("user_dashboard") {
                    self.checkAccount(webView)
                }
            }
        }
    }

    nonisolated func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        Task { @MainActor in
            self.handleFailure(error)
        }
    }

    nonisolated func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!,
                 withError error: Error) {
        Task { @MainActor in
            self.handleFailure(error)
        }
    }

    /// The WebContent process crashed (out of memory, a WebKit bug, ...).
    /// Reload it; repeated crashes in a row are reported instead of looping
    /// silently. Nothing is installed or updated automatically.
    nonisolated func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        Task { @MainActor in
            let run = self.webProcessTerminations + 1
            self.webProcessTerminations = run
            DebugLog.w("web content process terminated (run \(run))")
            if run >= 3 {
                self.webProcessTerminations = 0
                self.presentEngineFailureAlert()
                return
            }
            webView.reload()
        }
    }

    /// Repeated WebContent crashes: guidance instead of an endless reload.
    /// The embedded browser is part of iOS, so there is nothing to reinstall.
    private func presentEngineFailureAlert() {
        let alert = UIAlertController(
            title: "Browser engine stopped",
            message: "The embedded browser (part of iOS) stopped repeatedly. Restart the app; if it keeps happening, update iOS or free up memory and storage.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "OK", style: .cancel))
        presentAlert(alert)
    }

    /// Best-effort offline serving: WKWebView cannot intercept https
    /// subresources, but a fully cached page can be shown from disk.
    private func handleFailure(_ error: Error) {
        let nsError = error as NSError
        guard nsError.domain == NSURLErrorDomain, nsError.code != NSURLErrorCancelled else { return }
        guard let url = lastRequestedURL ?? webView.url,
              let scheme = url.scheme, scheme == "http" || scheme == "https" else { return }
        currentURL = url
        let offlineCodes = [
            NSURLErrorNotConnectedToInternet,
            NSURLErrorNetworkConnectionLost,
            NSURLErrorCannotFindHost,
            NSURLErrorCannotConnectToHost,
            NSURLErrorTimedOut
        ]
        guard cacheFirst || !NetworkMonitor.shared.isOnline || offlineCodes.contains(nsError.code) else {
            isOffline = true
            return
        }
        // Reading the cached page and writing the preview file is disk I/O:
        // keep it off the main thread (A2-11).
        let target = url.absoluteString
        DispatchQueue.global(qos: .utility).async {
            let preview = OfflineStore.shared.previewFileURL(for: target)
            // Annotated: the UI hop below touches main-actor state.
            Task { @MainActor in
                if let preview = preview {
                    DebugLog.d("offline fallback: \(target)")
                    self.webView.loadFileURL(preview, allowingReadAccessTo: preview.deletingLastPathComponent())
                } else {
                    self.isOffline = true
                }
            }
        }
    }

    nonisolated static func isInternal(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else {
            return false
        }
        guard let host = url.host?.lowercased() else { return true }
        return internalHostSuffixes.contains { suffix in
            host == suffix || host.hasSuffix("." + suffix)
        }
    }

    /// The LMS itself (and its subdomains), without the login hosts.
    private nonisolated static func isSTIURL(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https",
              let host = url.host?.lowercased() else { return false }
        return host == "sti.edu" || host.hasSuffix(".sti.edu")
    }

    /// Schemes the page may hand to the system handler. Anything else
    /// (custom app schemes, ...) is ignored: page content must not launch
    /// arbitrary handlers. Same allow-list as the Linux port.
    private nonisolated static func isSafeExternalScheme(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased() else { return false }
        return scheme == "http" || scheme == "https"
            || scheme == "mailto" || scheme == "tel" || scheme == "sms"
    }

    /// Web links the embedded web view can display as a fallback.
    private nonisolated static func isWebURL(_ url: URL) -> Bool {
        guard let scheme = url.scheme?.lowercased() else { return false }
        return scheme == "http" || scheme == "https"
    }

    private nonisolated static let internalHostSuffixes = [
        "sti.edu", "neolms.com",
        "microsoftonline.com", "microsoftonline-p.com", "microsoft.com",
        "live.com", "office.com", "msauth.net", "msftauth.net", "windows.net"
    ]
}

/// One-shot allowance for a URL the user chose to load in the app after the
/// system opener found no handler. The navigation delegate reads it off the
/// main actor, so a lock guards it.
private enum InAppNavigation {
    private static let lock = NSLock()
    private static var allowed: URL?

    static func allow(_ url: URL) {
        lock.lock()
        defer { lock.unlock() }
        allowed = url
    }

    /// True (once) when `url` is the link the user asked to open in the app.
    static func consume(_ url: URL) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard allowed == url else { return false }
        allowed = nil
        return true
    }
}

/// Picks download destinations. WebKit creates the file only after the
/// destination callback returns, so two overlapping downloads could
/// otherwise choose the same name: chosen paths are reserved until their
/// download finishes or fails.
private enum DownloadDestinations {
    private static let lock = NSLock()
    private static var reserved: Set<String> = []
    /// Reservation per in-flight download, so it can be released instead of
    /// growing for the whole session.
    private static var byDownload: [ObjectIdentifier: String] = [:]

    static func pick(for download: WKDownload, _ choose: (Set<String>) -> URL) -> URL {
        lock.lock()
        defer { lock.unlock() }
        let url = choose(reserved)
        reserved.insert(url.path)
        byDownload[ObjectIdentifier(download)] = url.path
        return url
    }

    /// Frees the name once WebKit is done with the download: a finished
    /// file is then found by the fileExists check instead.
    static func release(for download: WKDownload) {
        lock.lock()
        defer { lock.unlock() }
        if let path = byDownload.removeValue(forKey: ObjectIdentifier(download)) {
            reserved.remove(path)
        }
    }
}

extension WebController: WKDownloadDelegate {
    nonisolated func download(_ download: WKDownload, decideDestinationUsing response: URLResponse,
                 suggestedFilename: String,
                 completionHandler: @escaping (URL?) -> Void) {
        let destination = Self.downloadDestination(suggestedFilename, for: download)
        let name = destination?.lastPathComponent ?? suggestedFilename
        Task { @MainActor in
            self.showDownloadStatus("Downloading \(name)...", sticky: true)
        }
        completionHandler(destination)
    }

    nonisolated func downloadDidFinish(_ download: WKDownload) {
        DownloadDestinations.release(for: download)
        Task { @MainActor in
            self.showDownloadStatus("Download finished", sticky: false)
        }
    }

    nonisolated func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        DownloadDestinations.release(for: download)
        Task { @MainActor in
            self.showDownloadStatus("Download failed: \(error.localizedDescription)", sticky: false)
        }
    }
}

extension WebController: WKUIDelegate {
    // target="_blank" links (e.g. parts of the Microsoft login) load in the
    // same web view so the session stays in one cookie jar.
    nonisolated func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction,
                 windowFeatures: WKWindowFeatures) -> WKWebView? {
        // Load the original request, not just its URL: a form popup may be a
        // POST whose body would otherwise be dropped. The cache policy is
        // the same as every other in-app load.
        guard navigationAction.request.url != nil else { return nil }
        Task { @MainActor in
            webView.load(self.request(for: navigationAction.request))
        }
        return nil
    }
}

struct WebView: UIViewRepresentable {
    @ObservedObject var controller: WebController

    func makeUIView(context: Context) -> WKWebView {
        controller.webView
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
