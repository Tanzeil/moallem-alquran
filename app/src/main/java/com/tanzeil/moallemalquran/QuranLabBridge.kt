package com.tanzeil.moallemalquran

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * Android speech-recognition bridge for Quran recitation.
 * Uses the speech service available on the device; no Quran Lab API key is needed.
 */
class QuranLabBridge(context: Context, private val webView: WebView) {
    private val activity = context as Activity
    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var listening = false
    @Volatile private var closed = false

    private fun js(callback: String, message: String) {
        val safe = JSONObject.quote(message)
        webView.post {
            if (!closed) webView.evaluateJavascript("window.$callback && window.$callback($safe)", null)
        }
    }

    @JavascriptInterface
    fun setTargetAyah(surah: Int, ayah: Int) {
        // The web page stores the selected verse and performs the text comparison.
    }

    @JavascriptInterface
    fun prepareModel() {
        // Kept for compatibility with older page versions; Android speech needs no model download.
        js("onQuranLabStatus", "التسميع الصوتي جاهز. اضغطي ابدئي التسميع.")
    }

    @JavascriptInterface
    fun startListening() {
        if (closed) return
        activity.runOnUiThread {
            if (closed) return@runOnUiThread
            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                js("onQuranLabStatus", "اسمحي للتطبيق باستخدام الميكروفون، ثم اضغطي بدء التسميع مرة أخرى.")
                (activity as MainActivity).requestAudioPermissionForRecitation()
                return@runOnUiThread
            }
            if (listening) {
                js("onQuranLabStatus", "التسجيل يعمل بالفعل. اقرئي الآية أو اضغطي إيقاف.")
                return@runOnUiThread
            }
            if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
                js("onQuranLabStatus", "خدمة التعرف على الكلام غير متاحة على هذا الهاتف. فعّلي خدمة Google للتعرف على الكلام أو ثبّتي خدمة متوافقة.")
                return@runOnUiThread
            }
            try {
                recognizer?.destroy()
                recognizer = SpeechRecognizer.createSpeechRecognizer(activity).also { speech ->
                    speech.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            listening = true
                            js("onQuranLabStatus", "الميكروفون يعمل الآن 🎙️ اقرئي الآية بصوت واضح.")
                        }
                        override fun onBeginningOfSpeech() {
                            js("onQuranLabStatus", "سمعت صوتك. جاري تحويل التلاوة إلى نص...")
                        }
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {
                            js("onQuranLabStatus", "انتهى الصوت. جاري تجهيز النص...")
                        }
                        override fun onError(error: Int) {
                            listening = false
                            val message = when (error) {
                                SpeechRecognizer.ERROR_AUDIO -> "حدثت مشكلة في إدخال الصوت. أغلقي أي تطبيق يستخدم الميكروفون ثم حاولي."
                                SpeechRecognizer.ERROR_CLIENT -> "تعذر تشغيل خدمة التعرف الصوتي. أعيدي المحاولة."
                                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "إذن الميكروفون غير متاح. راجعي أذونات التطبيق."
                                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "تعذر الاتصال بخدمة التعرف الصوتي. تحققي من الإنترنت."
                                SpeechRecognizer.ERROR_NO_MATCH -> "لم أتمكن من تمييز كلمات. اقتربي من الهاتف وأعيدي القراءة بوضوح."
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "خدمة التعرف مشغولة. انتظري قليلاً ثم حاولي."
                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "لم أسمع قراءة. اضغطي بدء ثم ابدئي القراءة مباشرة."
                                else -> "توقف التعرف الصوتي بسبب خطأ ($error). حاولي مرة أخرى."
                            }
                            js("onQuranLabStatus", message)
                        }
                        override fun onResults(results: Bundle?) {
                            listening = false
                            val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val recognized = texts?.firstOrNull().orEmpty()
                            if (recognized.isNotBlank()) {
                                js("onQuranLabHeard", recognized)
                                js("onQuranLabStatus", "تم تسجيل التلاوة وتحويلها إلى نص. راجعي نتيجة المقارنة أدناه.")
                            } else {
                                js("onQuranLabStatus", "انتهى التسجيل لكن لم أتعرف على كلمات. أعيدي المحاولة.")
                            }
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val texts = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val partial = texts?.firstOrNull().orEmpty()
                            if (partial.isNotBlank()) {
                                js("onQuranLabHeard", partial)
                                js("onQuranLabStatus", "الميكروفون يستقبل صوتك ويحوّله إلى نص...")
                            }
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar")
                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "اقرئي الآية بصوت واضح")
                }
                js("onQuranLabHeard", "بانتظار صوتك...")
                js("onQuranLabStatus", "جاري فتح الميكروفون...")
                recognizer?.startListening(intent)
            } catch (error: Exception) {
                listening = false
                js("onQuranLabStatus", "تعذر تشغيل الميكروفون: ${error.message ?: "خطأ غير معروف"}")
            }
        }
    }

    @JavascriptInterface
    fun stopListening() {
        activity.runOnUiThread {
            try {
                recognizer?.stopListening()
                recognizer?.cancel()
                listening = false
                js("onQuranLabStatus", "تم إيقاف التسجيل.")
            } catch (error: Exception) {
                js("onQuranLabStatus", "تم طلب إيقاف التسجيل.")
            }
        }
    }

    fun close() {
        closed = true
        activity.runOnUiThread {
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {
            }
            recognizer = null
            listening = false
        }
    }
}
