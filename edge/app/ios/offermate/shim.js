// The page's side of OfferMate's iPhone shell (src/offermate/shell.ts, NativeShell): it passes requests to
// OfferMateShell.swift, which takes them from the app's own page only. No share sheet entry on iPhone yet, so nothing is
// ever shared, and the page's own env(safe-area-inset-*) say where the notch is.
(function () {
  if (location.protocol !== "tauri:") return;
  var ask = function (what) { window.webkit.messageHandlers.offermate.postMessage(what); };
  window.OfferMateShell = {
    openStore: function (url, name, hosts) { ask({ url: String(url), name: String(name), hosts: String(hosts) }); },
    buyAt: function (url, name, hosts, order) { ask({ url: String(url), name: String(name), hosts: String(hosts), order: String(order) }); },
    takeShared: function () { return ""; },
    insets: function () { return ""; },
  };
})();
