// OfferMate's iPhone shell (ADR-042, ADR-045), put into the generated Tauri project by scripts/offermate-ios.mjs; the
// counterpart of android/offermate/MainActivity.kt. It opens stores inside the app. A store's page gets no bridge to the
// app: only this file reads it (reader.js, in a script world the page cannot touch), only on that store's own hosts, and
// what it read goes to the app as data. While a partner buys an order they won, it reads the bank's page instead
// (otp.js), only to compare the amount and confirm the code they filled in; the keyboard offers a code that arrived by itself.
import UIKit
import WebKit

/// Called by main.mm before the app starts: waits for Tauri's web view and connects to it.
@_cdecl("offermate_shell_start")
public func offermateShellStart() {
    NotificationCenter.default.addObserver(forName: UIApplication.didFinishLaunchingNotification, object: nil, queue: .main) { _ in Shell.shared.connect() }
}

private final class Shell: NSObject, WKScriptMessageHandler {
    static let shared = Shell()
    private weak var app: WKWebView?

    func connect() {
        let windows = UIApplication.shared.connectedScenes.compactMap { ($0 as? UIWindowScene)?.windows }.flatMap { $0 } + UIApplication.shared.windows
        guard let web = windows.lazy.compactMap(Shell.webView).first else {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) { self.connect() }
            return
        }
        app = web
        web.scrollView.bounces = false
        web.isOpaque = false
        web.backgroundColor = Colour.page
        web.configuration.userContentController.add(self, name: "offermate")
    }

    private static func webView(in view: UIView) -> WKWebView? {
        if let web = view as? WKWebView { return web }
        for v in view.subviews { if let web = webView(in: v) { return web } }
        return nil
    }

    /// Only the app's own page asks, for a page on the hosts it names.
    func userContentController(_ controller: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let app, message.webView === app, message.frameInfo.isMainFrame, message.frameInfo.securityOrigin.protocol == "tauri",
              let ask = message.body as? [String: String], let name = ask["name"], let url = URL(string: ask["url"] ?? "") else { return }
        let hosts = (ask["hosts"] ?? "").split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces).lowercased() }.filter { !$0.isEmpty }
        guard onHosts(url, hosts) else { return }
        var order: Order?
        if let text = ask["order"] {
            guard let o = object(text), let minor = o["amountMinor"] as? Int, minor > 0 else { return }
            order = Order(minor: minor, hint: o["hint"] as? String ?? "")
        }
        guard let root = app.window?.rootViewController, root.presentedViewController == nil else { return }
        let page = StorePage(app: app, name: name, hosts: hosts, order: order, url: url)
        page.modalPresentationStyle = .fullScreen
        root.present(page, animated: true)
    }
}

private struct Order {
    let minor: Int
    let hint: String
}

private enum Colour {
    static let page = UIColor(red: 0xF8 / 255, green: 0xFA / 255, blue: 0xFC / 255, alpha: 1)
    static let ink = UIColor(red: 0x0F / 255, green: 0x17 / 255, blue: 0x2A / 255, alpha: 1)
    static let soft = UIColor(red: 0x58 / 255, green: 0x65 / 255, blue: 0x79 / 255, alpha: 1)
    static let brand = UIColor(red: 0xCF / 255, green: 0x45 / 255, blue: 0x08 / 255, alpha: 1)
}

private func onHosts(_ url: URL, _ hosts: [String]) -> Bool {
    guard url.scheme == "https", url.user == nil, url.password == nil, let host = url.host?.lowercased() else { return false }
    return hosts.contains { host == $0 || host.hasSuffix("." + $0) }
}

private func object(_ text: String) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: Data(text.utf8))) as? [String: Any]
}

private func json(_ value: Any) -> String? {
    (try? JSONSerialization.data(withJSONObject: value, options: [.sortedKeys])).flatMap { String(data: $0, encoding: .utf8) }
}

private func rupees(_ minor: Int) -> String {
    let f = NumberFormatter()
    f.numberStyle = .currency
    f.locale = Locale(identifier: "en_IN")
    f.currencyCode = "INR"
    return f.string(from: NSDecimalNumber(value: minor).dividing(by: 100)) ?? "₹\(Double(minor) / 100)"
}

/// A store's site under a bar that names where the shopper is, and over one that says what the agents can save there; or,
/// for a partner's order, exactly what to pay.
private final class StorePage: UIViewController, WKNavigationDelegate, WKUIDelegate {
    private static let readEvery = 1.2
    /// Indian banks' own domain (only RBI-regulated banks get one), and what the build adds (DIFME_OFFERMATE_OTP_HOSTS).
    private static let bankHosts = ["bank.in"] + OfferMateScripts.otpHosts

    private weak var app: WKWebView?
    private let hosts: [String]
    private let order: Order?
    private let start: URL
    private let web: WKWebView
    private var seen: String?
    private var confirmed = false
    private var timer: Timer?
    private var watching: [NSKeyValueObservation] = []

    private let where_ = StorePage.label(13, Colour.soft)
    private let heading = StorePage.label(15, Colour.ink, bold: true)
    private let detail = StorePage.label(13, Colour.soft)
    private let loading = UIProgressView(progressViewStyle: .bar)
    private let buy = UIButton(type: .system)
    private let back = UIButton(type: .system)
    private let shop = StorePage.label(16, Colour.ink, bold: true)

    init(app: WKWebView, name: String, hosts: [String], order: Order?, url: URL) {
        self.app = app
        self.hosts = hosts
        self.order = order
        start = url
        let c = WKWebViewConfiguration()
        c.allowsInlineMediaPlayback = true
        c.preferences.javaScriptCanOpenWindowsAutomatically = false
        web = WKWebView(frame: .zero, configuration: c)
        super.init(nibName: nil, bundle: nil)
        shop.text = name
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("not from a storyboard") }

    override var supportedInterfaceOrientations: UIInterfaceOrientationMask { .portrait }
    override var preferredStatusBarStyle: UIStatusBarStyle { .darkContent }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .white
        web.navigationDelegate = self
        web.uiDelegate = self
        web.allowsBackForwardNavigationGestures = true

        let close = UIButton(type: .system)
        close.setImage(UIImage(systemName: "xmark"), for: .normal)
        close.accessibilityLabel = "Close the store"
        close.addTarget(self, action: #selector(leave), for: .touchUpInside)
        back.setImage(UIImage(systemName: "chevron.backward"), for: .normal)
        back.accessibilityLabel = "Back"
        back.isHidden = true
        back.addTarget(self, action: #selector(goBack), for: .touchUpInside)
        for b in [close, back] {
            b.tintColor = Colour.ink
            b.widthAnchor.constraint(equalToConstant: 48).isActive = true
            b.heightAnchor.constraint(equalToConstant: 52).isActive = true
        }
        buy.setTitle("Buy it for me", for: .normal)
        buy.setTitleColor(.white, for: .normal)
        buy.titleLabel?.font = .systemFont(ofSize: 15, weight: .bold)
        buy.backgroundColor = Colour.brand
        buy.layer.cornerRadius = 12
        buy.isHidden = true
        buy.widthAnchor.constraint(equalToConstant: 128).isActive = true
        buy.heightAnchor.constraint(equalToConstant: 48).isActive = true
        buy.addTarget(self, action: #selector(buyIt), for: .touchUpInside)
        loading.progressTintColor = Colour.brand

        let names = UIStackView(arrangedSubviews: [shop, where_])
        names.axis = .vertical
        let header = UIStackView(arrangedSubviews: [close, back, names])
        header.alignment = .center
        let words = UIStackView(arrangedSubviews: [heading, detail])
        words.axis = .vertical
        let footer = UIStackView(arrangedSubviews: [words, buy])
        footer.alignment = .center
        footer.spacing = 12
        footer.isLayoutMarginsRelativeArrangement = true
        footer.directionalLayoutMargins = .init(top: 10, leading: 16, bottom: 10, trailing: 16)
        let all = UIStackView(arrangedSubviews: [header, loading, web, footer])
        all.axis = .vertical
        all.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(all)
        let safe = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            all.topAnchor.constraint(equalTo: safe.topAnchor), all.bottomAnchor.constraint(equalTo: safe.bottomAnchor),
            all.leadingAnchor.constraint(equalTo: safe.leadingAnchor), all.trailingAnchor.constraint(equalTo: safe.trailingAnchor),
        ])
        watching = [
            web.observe(\.url) { [weak self] _, _ in self?.moved() },
            web.observe(\.canGoBack) { [weak self] web, _ in self?.back.isHidden = !web.canGoBack },
            web.observe(\.estimatedProgress) { [weak self] web, _ in
                self?.loading.progress = Float(web.estimatedProgress)
                self?.loading.alpha = web.estimatedProgress < 1 ? 1 : 0
            },
        ]
        idle()
        web.load(URLRequest(url: start))
        timer = Timer.scheduledTimer(withTimeInterval: StorePage.readEvery, repeats: true) { [weak self] _ in
            guard let self else { return }
            if let order = self.order { self.checkBank(order) } else { self.read() }
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        guard isBeingDismissed else { return }
        timer?.invalidate()
        timer = nil
        web.stopLoading()
    }

    @objc private func leave() { dismiss(animated: true) }

    @objc private func goBack() { web.goBack() }

    @objc private func buyIt() {
        guard let page = seen else { return }
        let app = app
        dismiss(animated: true) { app?.evaluateJavaScript("window.offermateBuy && window.offermateBuy(\(page)); null") }
    }

    // https only: links into the store's own app and the like stay where they are
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let scheme = action.request.url?.scheme
        decisionHandler(scheme == "https" || (action.targetFrame?.isMainFrame == false && scheme == "about") ? .allow : .cancel)
    }

    /// A link that asks for a new window opens in this one.
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if action.targetFrame == nil, action.request.url?.scheme == "https" { webView.load(action.request) }
        return nil
    }

    /// A new address: the bar names it, and what was read on the last page is over.
    private func moved() {
        where_.text = web.url?.host
        guard let seen, object(seen)?["url"] as? String != web.url?.absoluteString else { return }
        self.seen = nil
        buy.isHidden = true
        idle()
    }

    private func idle() {
        if let order { say("Pay exactly \(rupees(order.minor))", order.hint) } else { say("Your agents are with you", "Open a product to see what they can save.") }
    }

    private func say(_ line: String, _ more: String) {
        heading.text = line
        detail.text = more
    }

    /// Runs our script on the page, apart from the page's own scripts; its one answer is a JSON string.
    private func run(_ script: String, _ done: @escaping ([String: Any]) -> Void) {
        web.evaluateJavaScript(script, in: nil, in: .defaultClient) { [weak self] result in
            guard self?.timer != nil, case .success(let value) = result, let text = value as? String, let page = object(text) else { return }
            done(page)
        }
    }

    /// On the bank's page (otp.js checks the host itself): warns when it asks for another amount, and confirms one
    /// complete code for this order. After that the partner confirms by themselves, so a refused code is never sent again.
    private func checkBank(_ order: Order) {
        guard let url = web.url else { return }
        guard web.estimatedProgress >= 0.6, onHosts(url, StorePage.bankHosts), let hosts = json(StorePage.bankHosts) else { return idle() }
        run("\(OfferMateScripts.bank)(\(hosts), \(order.minor), \(!confirmed))") { page in
            guard page["bank"] as? Bool == true else { return }
            if page["confirmed"] as? Bool == true { self.confirmed = true }
            switch page["amount"] as? String {
            case "same": self.say("Your bank shows \(rupees(order.minor)), as it should", "Enter the code your bank sent you.")
            case "other": self.say("Stop: check the amount", "It should be \(rupees(order.minor)). This page shows something else.")
            default: self.say("Check that it says \(rupees(order.minor))", "Then enter the code your bank sent you.")
            }
        }
    }

    /// Reads the page the shopper is on, on this store's hosts only; reader.js reads no sign-in, address or payment page.
    private func read() {
        guard let url = web.url, web.estimatedProgress >= 0.6, onHosts(url, hosts) else { return }
        run(OfferMateScripts.reader) { page in
            var page = page
            page["url"] = url.absoluteString
            guard self.web.url == url, page["step"] as? String == "product", (page["price"] as? NSNumber)?.doubleValue ?? 0 > 0, let now = json(page), now != self.seen else { return }
            self.app?.evaluateJavaScript("window.offermateSeen ? window.offermateSeen(\(now)) : null") { said, _ in
                guard self.timer != nil, self.web.url == url, let said = said as? [String: Any] else { return }
                self.seen = now
                self.say(said["title"] as? String ?? "", said["detail"] as? String ?? "")
                self.buy.isHidden = false
            }
        }
    }

    private static func label(_ size: CGFloat, _ colour: UIColor, bold: Bool = false) -> UILabel {
        let l = UILabel()
        l.font = .systemFont(ofSize: size, weight: bold ? .bold : .regular)
        l.textColor = colour
        l.lineBreakMode = .byTruncatingTail
        return l
    }
}
