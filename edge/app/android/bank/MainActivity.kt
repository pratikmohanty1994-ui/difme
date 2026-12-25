// The bank app's Android shell (ADR-016), put into the generated Tauri project by scripts/bank-android.mjs, and without the
// sync the standalone wallet's (ADR-039, scripts/wallet-android.mjs). It gives the
// page Back and the size of the system bars and keyboard, keeps other apps from seeing the screen, and plans the sync that
// runs while the app is closed.
package __PACKAGE__

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.difme.background.SyncJob

class MainActivity : TauriActivity() {
  private var app: WebView? = null
  @Volatile private var insets = "0,0"

  private val back = object : OnBackPressedCallback(true) {
    override fun handleOnBackPressed() {
      val web = app ?: return leave()
      web.evaluateJavascript("!!(window.difmeBack && window.difmeBack())") { if (it != "true") leave() }
    }
  }

  /** The callback added last is asked first, and Tauri adds its own while it starts. */
  private fun backFirst() {
    back.remove()
    onBackPressedDispatcher.addCallback(this, back)
  }

  /** Leaves like the Home button does, so coming back finds the app as it was. */
  private fun leave() {
    moveTaskToBack(true)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    // no screenshots, recordings or previews of somebody's account or credentials; the demo has nobody's
    if (__SECURE__) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
    ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { view, all ->
      val bars = all.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
      val keyboard = all.getInsets(WindowInsetsCompat.Type.ime()).bottom
      view.setPadding(bars.left, 0, bars.right, keyboard)
      insets = "${toCss(bars.top)},${toCss(if (keyboard > 0) 0 else bars.bottom)}"
      app?.evaluateJavascript("window.difmeInsets && window.difmeInsets($insets)", null)
      WindowInsetsCompat.CONSUMED
    }
  }

  override fun onResume() {
    super.onResume()
    backFirst()
  }

  override fun onStop() {
    SyncJob.plan(this)
    super.onStop()
  }

  override fun onWebViewCreate(webView: WebView) {
    app = webView
    webView.overScrollMode = View.OVER_SCROLL_NEVER
    webView.addJavascriptInterface(Bridge(), "DifmeShell")
  }

  private fun toCss(px: Int) = Math.round(px / resources.displayMetrics.density)

  /** Called by the app's own page, on a thread of the web view. */
  private inner class Bridge {
    /** The page asks this once, when it starts: everything of Tauri's is in place by then. */
    @JavascriptInterface fun insets(): String {
      runOnUiThread { backFirst() }
      return this@MainActivity.insets
    }
  }
}
