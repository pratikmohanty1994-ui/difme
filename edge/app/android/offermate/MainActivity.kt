// OfferMate's Android shell (ADR-042, ADR-045), put into the generated Tauri project by scripts/offermate-android.mjs.
// It gives the web UI what it cannot do by itself: Back, the size of the system bars and keyboard, product links shared
// from other apps, and stores opened inside the app. A store's page gets no bridge to the app: only this class reads it
// (reader.js), only on that store's own hosts, and what it read goes to the app as data. While a partner buys an order
// they won, it reads the bank's page instead (otp.js), only to compare the amount and confirm the code they filled in.
package __PACKAGE__

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

class MainActivity : TauriActivity() {
  private var app: WebView? = null
  private var store: StorePage? = null
  private val speaker by lazy { Speaker(this) }
  @Volatile private var insets = "0,0"
  @Volatile private var shared = ""

  private val back = object : OnBackPressedCallback(true) {
    override fun handleOnBackPressed() {
      if (store?.back() == true) return
      val web = app ?: return leave()
      web.evaluateJavascript("!!(window.offermateBack && window.offermateBack())") { if (it != "true") leave() }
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
    val clear = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    enableEdgeToEdge(clear, clear)
    super.onCreate(savedInstanceState)
    if (savedInstanceState == null) takeShare(intent)
    ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { view, all ->
      val bars = all.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
      val keyboard = all.getInsets(WindowInsetsCompat.Type.ime()).bottom
      val bottom = if (keyboard > 0) 0 else bars.bottom
      view.setPadding(bars.left, 0, bars.right, keyboard)
      insets = "${toCss(bars.top)},${toCss(bottom)}"
      app?.evaluateJavascript("window.offermateInsets && window.offermateInsets($insets)", null)
      store?.fit(bars.top, bottom)
      WindowInsetsCompat.CONSUMED
    }
  }

  override fun onResume() {
    super.onResume()
    backFirst()
    store?.web?.onResume()
  }

  override fun onPause() {
    store?.web?.onPause()
    speaker.hush()
    super.onPause()
  }

  override fun onDestroy() {
    closeStore()
    speaker.close()
    super.onDestroy()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (takeShare(intent)) app?.evaluateJavascript("window.offermateShared && window.offermateShared()", null)
  }

  override fun onWebViewCreate(webView: WebView) {
    app = webView
    webView.setBackgroundColor(PAGE)
    webView.overScrollMode = View.OVER_SCROLL_NEVER
    webView.addJavascriptInterface(Bridge(), "OfferMateShell")
  }

  private fun toCss(px: Int) = Math.round(px / resources.displayMetrics.density)
  private fun dp(v: Int) = Math.round(v * resources.displayMetrics.density)

  private fun takeShare(intent: Intent?): Boolean {
    if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return false
    shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.take(MAX_SHARED) ?: return false
    return true
  }

  /** Called by the app's own page, on a thread of the web view. */
  private inner class Bridge {
    /** The page asks this once, when it starts: everything of Tauri's is in place by then. */
    @JavascriptInterface fun insets(): String {
      runOnUiThread { backFirst() }
      return this@MainActivity.insets
    }

    /** The page behind the status bar is dark: its clock and icons turn white. */
    @JavascriptInterface fun darkPage(dark: Boolean) {
      runOnUiThread { WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !dark }
    }

    /** Says an answer to somebody who spoke to the app; empty words stop it. */
    @JavascriptInterface fun speak(words: String) {
      runOnUiThread { if (words.isEmpty()) speaker.hush() else speaker.say(words.take(MAX_SPOKEN)) }
    }

    @JavascriptInterface fun takeShared(): String = shared.also { shared = "" }

    @JavascriptInterface fun openStore(url: String, name: String, hosts: String) {
      val names = hosts.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
      runOnUiThread { if (onHosts(Uri.parse(url), names)) openStorePage(url, name, names, null) }
    }

    /** A partner's order: what the bank's page has to show, and the line that says which card and code to use. */
    @JavascriptInterface fun buyAt(url: String, name: String, hosts: String, order: String) {
      val names = hosts.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
      val o = runCatching { JSONObject(order) }.getOrNull() ?: return
      val minor = o.optLong("amountMinor", 0)
      if (minor <= 0) return
      runOnUiThread { if (onHosts(Uri.parse(url), names)) openStorePage(url, name, names, Order(minor, o.optString("hint"))) }
    }
  }

  private class Order(val minor: Long, val hint: String)

  private fun rupees(minor: Long): String = NumberFormat.getCurrencyInstance(Locale("en", "IN")).format(BigDecimal.valueOf(minor, 2))

  private fun onHosts(uri: Uri, hosts: List<String>): Boolean {
    val host = uri.host?.lowercase() ?: return false
    return uri.scheme == "https" && uri.userInfo == null && hosts.any { host == it || host.endsWith(".$it") }
  }

  private fun openStorePage(url: String, name: String, hosts: List<String>, order: Order?) {
    closeStore()
    // a screen reader stays on the store, not on the app underneath it
    app?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    store = StorePage(name, hosts, order).also {
      addContentView(it.view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
      ViewCompat.requestApplyInsets(findViewById(android.R.id.content))
      it.web.loadUrl(url)
    }
  }

  private fun closeStore() {
    val s = store ?: return
    store = null
    s.close()
    app?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
  }

  /**
   * A store's site under a bar that names where the shopper is, and over one that says what the agents can save there; or,
   * for a partner's order, exactly what to pay.
   */
  @SuppressLint("SetJavaScriptEnabled")
  private inner class StorePage(name: String, private val hosts: List<String>, private val order: Order?) {
    private val reader = assets.open("reader.js").bufferedReader().use { it.readText() }
    private val bank = assets.open("otp.js").bufferedReader().use { it.readText() }
    private var seen: String? = null
    private var confirmed = false
    private var open = true
    private val where = label(13f, SOFT)
    private val title = label(15f, INK, bold = true)
    private val detail = label(13f, SOFT)
    private val buy = TextView(this@MainActivity).apply {
      text = "Buy it for me"
      setTextColor(Color.WHITE)
      textSize = 15f
      typeface = Typeface.DEFAULT_BOLD
      gravity = Gravity.CENTER
      minHeight = dp(48)
      setPadding(dp(18), 0, dp(18), 0)
      background = GradientDrawable().apply { setColor(BRAND); cornerRadius = dp(12).toFloat() }
      visibility = View.GONE
      setOnClickListener { seen?.let { page -> closeStore(); app?.evaluateJavascript("window.offermateBuy && window.offermateBuy($page)", null) } }
    }
    private val loading = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
    private val header = row().apply {
      addView(label(22f, INK).apply {
        text = "✕"
        gravity = Gravity.CENTER
        contentDescription = "Close the store"
        setOnClickListener { closeStore() }
      }, LinearLayout.LayoutParams(dp(48), dp(52)))
      addView(column().apply { addView(label(16f, INK, bold = true).apply { text = name }); addView(where) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }
    private val footer = row().apply {
      addView(column().apply { setPadding(0, dp(10), dp(12), dp(10)); addView(title); addView(detail) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
      addView(buy)
    }
    val web = WebView(this@MainActivity).apply {
      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        setGeolocationEnabled(false)
      }
      webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, value: Int) {
          loading.progress = value
          loading.visibility = if (value < 100) View.VISIBLE else View.INVISIBLE
        }
      }
      webViewClient = object : WebViewClient() {
        // https only: links into the store's own app and the like stay where they are
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.url.scheme != "https"

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) = show(url)

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) = show(url)
      }
    }
    val view = column().apply {
      setBackgroundColor(Color.WHITE)
      isClickable = true
      addView(header)
      addView(loading, LinearLayout.LayoutParams(MATCH_PARENT, dp(3)))
      addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
      addView(footer)
    }
    private val again = object : Runnable {
      override fun run() {
        if (!open) return
        if (order == null) read() else checkBank(order)
        view.postDelayed(this, READ_EVERY_MS)
      }
    }

    init {
      idle()
      view.postDelayed(again, READ_EVERY_MS)
    }

    fun fit(topPx: Int, bottomPx: Int) {
      header.setPadding(dp(4), topPx, dp(16), 0)
      footer.setPadding(dp(16), 0, dp(16), bottomPx)
    }

    fun back(): Boolean {
      if (web.canGoBack()) web.goBack() else closeStore()
      return true
    }

    fun close() {
      open = false
      view.removeCallbacks(again)
      (view.parent as? android.view.ViewGroup)?.removeView(view)
      web.stopLoading()
      web.destroy()
    }

    /** A new address: the bar names it, and what was read on the last page is over. */
    private fun show(url: String) {
      where.text = Uri.parse(url).host.orEmpty()
      if (seen == null || JSONObject(seen!!).optString("url") == url) return
      seen = null
      buy.visibility = View.GONE
      idle()
    }

    private fun idle() {
      if (order == null) say("Your agents are with you", "Open a product to see what they can save.")
      else say("Pay exactly ${rupees(order.minor)}", order.hint)
    }

    /**
     * On the bank's page (otp.js checks the host itself): warns when it asks for another amount, and confirms one complete
     * code for this order. After that the partner confirms by themselves, so a code the bank refused is never sent again.
     */
    private fun checkBank(order: Order) {
      val url = web.url ?: return
      if (web.progress < 60 || !onHosts(Uri.parse(url), BANK_HOSTS)) return idle()
      web.evaluateJavascript("$bank(${JSONArray(BANK_HOSTS)}, ${order.minor}, ${!confirmed})") { raw ->
        val page = runCatching { JSONObject(JSONTokener(raw).nextValue() as String) }.getOrNull()
        if (!open || page == null || !page.optBoolean("bank")) return@evaluateJavascript
        if (page.optBoolean("confirmed")) confirmed = true
        when (page.optString("amount")) {
          "same" -> say("Your bank shows ${rupees(order.minor)}, as it should", "Enter the code your bank sent you.")
          "other" -> say("Stop: check the amount", "It should be ${rupees(order.minor)}. This page shows something else.")
          else -> say("Check that it says ${rupees(order.minor)}", "Then enter the code your bank sent you.")
        }
      }
    }

    private fun say(line: String, more: String) {
      title.text = line
      detail.text = more
    }

    /** Reads the page the shopper is on, on this store's hosts only; reader.js reads no sign-in, address or payment page. */
    private fun read() {
      val url = web.url ?: return
      if (web.progress < 60 || !onHosts(Uri.parse(url), hosts)) return
      web.evaluateJavascript(reader) { raw ->
        val page = runCatching { JSONObject(JSONTokener(raw).nextValue() as String).put("url", url) }.getOrNull()
        if (!open || page == null || web.url != url || page.optString("step") != "product" || page.optDouble("price", 0.0) <= 0) return@evaluateJavascript
        val now = page.toString()
        if (now == seen) return@evaluateJavascript
        app?.evaluateJavascript("window.offermateSeen ? window.offermateSeen($now) : null") { answer ->
          val said = runCatching { JSONObject(answer) }.getOrNull()
          if (!open || said == null || web.url != url) return@evaluateJavascript
          seen = now
          say(said.optString("title"), said.optString("detail"))
          buy.visibility = View.VISIBLE
        }
      }
    }

    private fun row() = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Color.WHITE) }
    private fun column() = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
    private fun label(size: Float, color: Int, bold: Boolean = false) = TextView(this@MainActivity).apply {
      textSize = size
      setTextColor(color)
      if (bold) typeface = Typeface.DEFAULT_BOLD
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
    }
  }

  private companion object {
    const val MAX_SHARED = 2_000
    const val MAX_SPOKEN = 300
    const val READ_EVERY_MS = 1_200L
    /** Indian banks' own domain (only RBI-regulated banks get one), and what the build adds (DIFME_OFFERMATE_OTP_HOSTS). */
    val BANK_HOSTS = listOf("bank.in") + "__OTP_HOSTS__".split(',').filter { it.isNotEmpty() }
    val PAGE = Color.rgb(0xF8, 0xFA, 0xFC)
    val INK = Color.rgb(0x0F, 0x17, 0x2A)
    val SOFT = Color.rgb(0x58, 0x65, 0x79)
    val BRAND = Color.rgb(0xCF, 0x45, 0x08)
  }
}
