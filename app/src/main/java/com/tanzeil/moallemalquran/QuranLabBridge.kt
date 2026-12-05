package com.tanzeil.moallemalquran

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import ai.quranlab.tajweedformer.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Native bridge to Quran Lab TajweedFormer V4. */
class QuranLabBridge(context: Context, private val webView: WebView) {
    companion object { @Volatile private var sharedClient: TajweedClient? = null }
    private val appContext = context.applicationContext
    private val hostActivity = context as? MainActivity
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var closed = false
    private var model: TajweedModel? = null
    private var session: TajweedSession? = null
    private var targetSurah = 1
    private var targetAyah = 1
    private var loading = false

    private fun js(callback: String, message: String) {
        val safe = JSONObject.quote(message)
        webView.post { if (!closed) webView.evaluateJavascript("window." + callback + " && window." + callback + "(" + safe + ")", null) }
    }
    private fun jsJson(callback: String, value: JSONObject) {
        webView.post { if (!closed) webView.evaluateJavascript("window." + callback + " && window." + callback + "(" + value.toString() + ")", null) }
    }
    private fun client(): TajweedClient {
        val key = BuildConfig.QURANLAB_KEY.trim()
        if (!key.startsWith("qlk_v1_")) throw IllegalStateException("مفتاح تطبيق Quran Lab غير مضاف. أضيفي QURANLAB_KEY في GitHub Secrets ثم أعيدي بناء التطبيق.")
        return sharedClient ?: synchronized(QuranLabBridge::class.java) {
            sharedClient ?: TajweedClient(appContext, key).also { sharedClient = it }
        }
    }
    /** Ask the Activity for Android's runtime microphone permission before opening the recorder. */
    @JavascriptInterface fun requestMicrophonePermission() {
        hostActivity?.requestAudioPermissionForRecitation()
            ?: js("onQuranLabStatus", "تعذر طلب إذن الميكروفون من التطبيق. أغلقي التطبيق وافتحيه مجدداً.")
    }
    @JavascriptInterface fun setTargetAyah(surah: Int, ayah: Int) {
        if (surah in 1..114 && ayah > 0) { targetSurah = surah; targetAyah = ayah }
    }
    @JavascriptInterface fun prepareModel() {
        if (closed || loading || model != null) return
        loading = true
        scope.launch {
            try {
                js("onQuranLabStatus", "جاري تجهيز محرك التلاوة المتخصص لأول مرة. يلزم الإنترنت لتنزيل النموذج.")
                val c = client()
                c.prefetch { done, total -> js("onQuranLabStatus", "جاري تنزيل محرك التلاوة: " + (done / 1048576) + " من " + (total / 1048576) + " ميجابايت.") }
                model = c.model()
                try { model?.reference?.fetch() } catch (_: Exception) {}
                js("onQuranLabStatus", "محرك التلاوة المتخصص جاهز. اختاري آية ثم ابدئي التسميع.")
            } catch (e: TajweedError) {
                js("onQuranLabStatus", "تعذر تجهيز المحرك (" + e.code + "): " + e.message + " — " + e.fix)
            } catch (e: Exception) {
                js("onQuranLabStatus", e.message ?: "تعذر تجهيز محرك التلاوة. تحققي من المفتاح والإنترنت.")
            } finally { loading = false }
        }
    }
    @JavascriptInterface fun startListening() {
        if (closed) return
        if (session != null) { js("onQuranLabStatus", "التسميع يعمل بالفعل. اقرئي ثم اضغطي إنهاء وتحليل."); return }
        scope.launch {
            try {
                val activeModel = model ?: run {
                    js("onQuranLabStatus", "جاري تحميل محرك التلاوة...")
                    val c = client()
                    c.prefetch { done, total -> js("onQuranLabStatus", "تنزيل المحرك: " + (done / 1048576) + " / " + (total / 1048576) + " ميجابايت.") }
                    c.model().also { model = it }
                }
                if (activeModel.reference?.isDownloaded != true) try { activeModel.reference?.fetch() } catch (_: Exception) {}
                val active = activeModel.listen(TajweedSessionOptions(endOnSilenceMs = null))
                session = active
                js("onQuranLabStatus", "بدأ التسجيل المتواصل. اقرئي براحتك واضغطي إنهاء وتحليل عند الانتهاء.")
                active.chunks.collect { chunk ->
                    val d = chunk.decoded
                    js("onQuranLabHeard", d.text)
                    val tokens = JSONArray()
                    d.tokens.forEach { t -> tokens.put(JSONObject().put("sound", t.name).put("confidence", t.confidence.toDouble()).put("startMs", t.firstMs).put("endMs", t.lastMs)) }
                    jsJson("onQuranLabTokens", JSONObject().put("text", d.text).put("settled", d.settled).put("final", d.isFinal).put("tokens", tokens))
                }
            } catch (e: TajweedError) {
                session = null
                js("onQuranLabStatus", "تعذر التسميع (" + e.code + "): " + e.message + " — " + e.fix)
            } catch (e: Exception) {
                session = null
                js("onQuranLabStatus", e.message ?: "حدث خطأ أثناء تشغيل محرك التلاوة.")
            }
        }
    }
    @JavascriptInterface fun stopListening() {
        val active = session
        if (active == null) { js("onQuranLabStatus", "لا توجد جلسة تسميع نشطة."); return }
        scope.launch {
            try {
                js("onQuranLabStatus", "جاري إنهاء التلاوة وتحليلها...")
                val heads = active.finish()
                session = null
                val decoded = heads.decoded()
                js("onQuranLabHeard", decoded.text)
                js("onQuranLabAnalysis", "إشارات التحليل الصوتي المتاحة: " + heads.names.joinToString("، ") + ". هذه مخرجات النموذج وليست حكماً تلقائياً على صحة التجويد.")
                val expected = model?.reference?.let { try { it.units(targetSurah, targetAyah) } catch (_: Exception) { IntArray(0) } } ?: IntArray(0)
                val actual = decoded.tokens.map { it.id }.toIntArray()
                if (expected.isNotEmpty() && actual.isNotEmpty()) {
                    val distance = editDistance(expected, actual)
                    val matched = (expected.size - distance).coerceAtLeast(0)
                    js("onQuranLabCompare", "مطابقة الأصوات مع الآية المختارة: " + (matched * 100 / expected.size) + "% (" + matched + " من " + expected.size + " وحدة صوتية تقريباً). النسبة ليست درجة تجويد؛ راجعي مواضع الاختلاف مع معلّمة.")
                } else js("onQuranLabCompare", "اكتمل تحليل الصوت، لكن بيانات المقارنة المرجعية للآية لم تتوفر.")
                js("onQuranLabStatus", "انتهى التسميع وتحليل الجلسة.")
            } catch (e: TajweedError) {
                session = null
                js("onQuranLabStatus", "تعذر إنهاء التحليل (" + e.code + "): " + e.message + " — " + e.fix)
            } catch (e: Exception) {
                session = null
                js("onQuranLabStatus", e.message ?: "حدث خطأ عند إنهاء التسميع.")
            }
        }
    }
    private fun editDistance(a: IntArray, b: IntArray): Int {
        var prev = IntArray(b.size + 1) { it }
        for (i in a.indices) {
            val cur = IntArray(b.size + 1); cur[0] = i + 1
            for (j in b.indices) cur[j + 1] = minOf(cur[j] + 1, prev[j + 1] + 1, prev[j] + if (a[i] == b[j]) 0 else 1)
            prev = cur
        }
        return prev[b.size]
    }
    fun close() { closed = true; session?.cancel(); session = null; scope.cancel() }
}
