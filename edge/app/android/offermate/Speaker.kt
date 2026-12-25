package __PACKAGE__

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.accessibility.AccessibilityManager

/**
 * OfferMate's answers aloud (ADR-048), in the voice the phone already has. Only a voice that is installed and needs no
 * network is used; without one, on a silent phone, or while a screen reader talks, nothing is said. For the UI thread.
 */
class Speaker(private val context: Context) {
  private var engine: TextToSpeech? = null
  private var ready = false
  private var waiting = ""

  fun say(words: String) {
    if (context.getSystemService(AudioManager::class.java).ringerMode != AudioManager.RINGER_MODE_NORMAL) return
    if (context.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) return
    waiting = words
    if (ready) return speak()
    if (engine == null) engine = TextToSpeech(context.applicationContext) { status ->
      if (status == TextToSpeech.SUCCESS) Handler(Looper.getMainLooper()).post(::started)
    }
  }

  fun hush() {
    waiting = ""
    if (ready) engine?.stop()
  }

  fun close() {
    ready = false
    engine?.shutdown()
    engine = null
  }

  private fun started() {
    val e = engine ?: return
    val own = runCatching { e.voices }.getOrNull().orEmpty().filter {
      !it.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features && iso(it.locale::getISO3Language) == "eng"
    }
    val best = own.maxByOrNull { (if (iso(it.locale::getISO3Country) == "IND") 10_000 else 0) + it.quality } ?: return
    if (e.setVoice(best) != TextToSpeech.SUCCESS) return
    ready = true
    speak()
  }

  private fun speak() {
    if (waiting.isNotEmpty()) engine?.speak(waiting, TextToSpeech.QUEUE_FLUSH, null, "answer")
    waiting = ""
  }

  private fun iso(code: () -> String) = runCatching(code).getOrDefault("")
}
