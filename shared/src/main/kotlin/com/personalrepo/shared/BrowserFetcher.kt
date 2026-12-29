package com.personalrepo.shared

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import com.lagradost.cloudstream3.network.WebViewResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

class BrowserResponse(val status: Int, val body: String)

/**
 * İstekleri gizli bir WebView'ın İÇİNDEN (tarayıcının kendi fetch()'iyle) yapar.
 *
 * Neden: Bazı ağlarda Cloudflare, uygulamanın düz HTTP isteklerini (OkHttp) "challenge" ile engelliyor
 * ama gerçek tarayıcıyı doğrulama sormadan geçiriyor. Bu durumda cf_clearance çerezi hiç oluşmadığı için
 * CloudStream'in CloudflareKiller'ı boşuna bekleyip zaman aşımına düşüyor. Tarayıcının içinden yapılan
 * istekler ise tarayıcı muamelesi gördüğü için geçiyor.
 *
 * WebView bir kez sitenin kendi adresinde açılır; sonraki tüm istekler aynı köken üzerinden fetch() ile yapılır.
 * Tek WebView, ana iş parçacığında yönetilir.
 */
object BrowserFetcher {
    private const val TAG = "PersonalRepo"
    private const val BRIDGE = "PRBridge"
    private const val ORIGIN_TIMEOUT_MS = 60_000L
    private const val POLL_INTERVAL_MS = 400L
    // Aynı adrese yeniden yüklemede eski dokümanın durumunun yeni sayfa sanılmasını önler.
    private const val PAGE_SETTLE_MS = 500L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activityRef: WeakReference<Activity>? = null

    @Volatile
    private var lastChallengeAtMs: Long = 0L

    private const val VERIFY_AFTER_MS = 12_000L

    private val main = Handler(Looper.getMainLooper())
    private val originLock = Mutex()
    // A single WebView cannot safely navigate to another origin during an active fetch.
    private val requestLock = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<BrowserResponse>>()
    private val ids = AtomicLong()

    // Yalnızca ana iş parçacığında erişilir.
    private var webView: WebView? = null
    @Volatile private var pageWaiter: CompletableDeferred<Unit>? = null
    @Volatile private var loadingOrigin: String? = null
    @Volatile private var pageStarted: Boolean = false
    @Volatile private var pageStartedAtMs: Long = 0L
    @Volatile private var lastSeenUrl: String = ""
    @Volatile private var lastSeenTitle: String = ""

    @Volatile
    private var readyOrigin: String? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        var current: Context? = context
        while (current != null) {
            if (current is Activity) {
                activityRef = WeakReference(current)
                break
            }
            val next = (current as? ContextWrapper)?.baseContext
            if (next === current) break
            current = next
        }
    }

    // Büyük sayfa gövdeleri (arşiv ~840 KB) tek JS köprü çağrısıyla geçerken Binder sınırını
    // aşıp sessizce düşüyor; gövde parçalar hâlinde gönderilip burada birleştiriliyor.
    private val chunkStore = ConcurrentHashMap<String, ConcurrentHashMap<Int, String>>()
    private val chunkMeta = ConcurrentHashMap<String, Pair<Int, Int>>() // id -> (toplam parça, durum)

    @Suppress("unused")
    private class Bridge {
        @JavascriptInterface
        fun done(id: String, status: Int, body: String) {
            chunkStore.remove(id)
            chunkMeta.remove(id)
            pending.remove(id)?.complete(BrowserResponse(status, body))
        }

        @JavascriptInterface
        fun chunk(id: String, index: Int, total: Int, status: Int, body: String) {
            chunkMeta[id] = total to status
            val parts = chunkStore.getOrPut(id) { ConcurrentHashMap() }
            parts[index] = body
            if (parts.size >= total) {
                val assembled = (0 until total).joinToString("") { parts[it].orEmpty() }
                chunkStore.remove(id)
                chunkMeta.remove(id)
                pending.remove(id)?.complete(BrowserResponse(status, assembled))
            }
        }

        @JavascriptInterface
        fun fail(id: String, message: String) {
            chunkStore.remove(id)
            chunkMeta.remove(id)
            pending.remove(id)?.completeExceptionally(IOException("tarayıcı isteği başarısız: $message"))
        }
    }

    /** [url]'yi tarayıcı içinden ister. Yalnızca GET/POST ve aynı köken içindir. */
    suspend fun fetch(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        timeoutMs: Long = 60_000L,
    ): BrowserResponse = requestLock.withLock {
        val origin = originOf(url)
        ensureOrigin(origin)
        val first = executeFetch(url, method, headers, body, timeoutMs)
        if (looksLikeChallengeBody(first.status, first.body)) {
            Log.w(TAG, "Tarayıcı isteği Cloudflare doğrulamasına çarptı, köken yeniden yükleniyor: $origin")
            readyOrigin = null
            ensureOrigin(origin)
            return@withLock executeFetch(url, method, headers, body, timeoutMs)
        }
        first
    }

    private suspend fun executeFetch(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Long,
    ): BrowserResponse {
        val id = "r${ids.incrementAndGet()}"
        val result = CompletableDeferred<BrowserResponse>()
        pending[id] = result

        val opts = JSONObject()
        opts.put("method", method)
        opts.put("credentials", "include")
        opts.put("cache", "no-store")
        val h = JSONObject()
        headers.forEach { (k, v) -> if (k.lowercase() !in FORBIDDEN_HEADERS) h.put(k, v) }
        opts.put("headers", h)
        if (body != null) opts.put("body", body)

        val js = "(function(){fetch(" + JSONObject.quote(url) + "," + opts + ")" +
            ".then(function(r){return r.text().then(function(t){" +
            "var CS=100000,total=Math.max(1,Math.ceil(t.length/CS));" +
            "for(var i=0;i<total;i++){" + BRIDGE + ".chunk('" + id + "',i,total,r.status,t.slice(i*CS,(i+1)*CS));}" +
            "});})" +
            ".catch(function(e){" + BRIDGE + ".fail('" + id + "',String(e));});})();"

        main.post {
            val wv = webView
            if (wv == null) {
                pending.remove(id)?.completeExceptionally(IOException("tarayıcı hazır değil"))
            } else {
                wv.evaluateJavascript(js, null)
            }
        }

        try {
            return withTimeoutOrNull(timeoutMs) { result.await() }
                ?: throw IOException("Tarayıcı isteği zaman aşımına uğradı.")
        } finally {
            pending.remove(id)
            chunkStore.remove(id)
            chunkMeta.remove(id)
        }
    }

    private suspend fun ensureOrigin(origin: String) {
        if (readyOrigin == origin) return
        originLock.withLock {
            if (readyOrigin == origin) return
            val context = appContext ?: throw IOException("BrowserFetcher.init() çağrılmadı")
            val waiter = CompletableDeferred<Unit>()
            main.post {
                if (!waiter.isActive) return@post
                try {
                    val wv = webView ?: createWebView(context).also { webView = it }
                    pageWaiter = waiter
                    loadingOrigin = origin
                    pageStarted = false
                    pageStartedAtMs = 0L
                    lastChallengeAtMs = 0L
                    lastSeenUrl = ""
                    lastSeenTitle = ""
                    wv.loadUrl("$origin/")
                } catch (e: Throwable) {
                    waiter.completeExceptionally(IOException("WebView açılamadı: ${e.message}"))
                }
            }
            try {
                withTimeout(ORIGIN_TIMEOUT_MS) {
                    coroutineScope {
                        val verifyShown = AtomicBoolean(false)
                        val poller = launch {
                            while (isActive && !waiter.isCompleted) {
                                delay(POLL_INTERVAL_MS)
                                if (waiter.isCompleted) break
                                try {
                                    checkPageOnce()
                                } catch (_: Exception) {
                                    // Polling hatası bekleme döngüsünü bozmamalı; sonraki turda tekrar denenir.
                                }
                                // Gizli WebView doğrulamada takıldıysa görünür pencereyle kullanıcıya tamamlat.
                                val startedAt = pageStartedAtMs
                                if (!verifyShown.get() && pageWaiter === waiter && pageStarted &&
                                    startedAt > 0L && lastChallengeAtMs > 0L &&
                                    System.currentTimeMillis() - startedAt > VERIFY_AFTER_MS &&
                                    verifyShown.compareAndSet(false, true)
                                ) {
                                    val shown = showVerifyDialog(origin) { ok ->
                                        if (ok) {
                                            main.post {
                                                val wv = webView
                                                pageStarted = false
                                                pageStartedAtMs = 0L
                                                lastChallengeAtMs = 0L
                                                verifyShown.set(false)
                                                runCatching { wv?.loadUrl("$origin/") }
                                            }
                                        } else if (pageWaiter === waiter && !waiter.isCompleted) {
                                            waiter.completeExceptionally(
                                                IOException("Cloudflare doğrulaması tamamlanmadı. Eklenti ayarlarından 'Doğrula (WebView)' ile doğrulamayı yapıp yeniden deneyin.")
                                            )
                                        }
                                    }
                                    if (!shown) verifyShown.set(true)
                                }
                            }
                        }
                        try {
                            waiter.await()
                        } finally {
                            poller.cancel()
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                if (pageWaiter === waiter) pageWaiter = null
                waiter.cancel()
                currentCoroutineContext().ensureActive()
                throw IOException(
                    "Site tarayıcıda da açılamadı (Cloudflare doğrulaması geçilemedi). " +
                        "Eklenti ayarlarından 'Doğrula (WebView)' ile doğrulamayı tamamlayıp yeniden deneyin. " +
                        "[origin=$origin, lastUrl=$lastSeenUrl, lastTitle=$lastSeenTitle]"
                )
            } catch (e: CancellationException) {
                if (pageWaiter === waiter) pageWaiter = null
                waiter.cancel()
                throw e
            } catch (e: Throwable) {
                if (pageWaiter === waiter) pageWaiter = null
                throw e
            }
            readyOrigin = origin
            Log.d(TAG, "Tarayıcı kökeni hazır: $origin")
        }
    }

    private data class PageState(
        val title: String,
        val url: String,
        val challenge: Boolean,
        val readyState: String,
    )

    private fun parsePageState(raw: String?): PageState? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            // evaluateJavascript sonucu JSON ile kaplanmış bir JSON metnidir: iki kez çözülür.
            val decoded = JSONTokener(raw).nextValue() as? String ?: return null
            val obj = JSONObject(decoded)
            PageState(
                title = obj.optString("t"),
                url = obj.optString("u"),
                challenge = obj.optBoolean("c", true),
                readyState = obj.optString("rs"),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun evaluateState(view: WebView, onResult: (PageState?) -> Unit) {
        try {
            view.evaluateJavascript(PAGE_STATE_JS) { raw -> onResult(parsePageState(raw)) }
        } catch (_: Throwable) {
            onResult(null)
        }
    }

    private fun handleState(waiter: CompletableDeferred<Unit>, state: PageState?) {
        if (state == null || waiter.isCompleted || pageWaiter !== waiter) return
        if (state.url.isNotBlank()) lastSeenUrl = state.url
        if (state.title.isNotBlank()) lastSeenTitle = state.title
        if (state.challenge) lastChallengeAtMs = System.currentTimeMillis()
        val expected = loadingOrigin ?: return
        if (!pageStarted) return
        val startedAt = pageStartedAtMs
        if (startedAt == 0L || System.currentTimeMillis() - startedAt < PAGE_SETTLE_MS) return
        val currentOrigin = runCatching { originOf(state.url) }.getOrNull() ?: return
        if (!sameSiteOrigin(currentOrigin, expected)) return
        if (state.challenge || state.title.isBlank()) return
        if (state.readyState != "interactive" && state.readyState != "complete") return
        runCatching { CookieManager.getInstance().flush() }
        waiter.complete(Unit)
    }

    private suspend fun checkPageOnce() {
        val waiter = pageWaiter ?: return
        if (waiter.isCompleted) return
        val state = suspendCancellableCoroutine<PageState?> { cont ->
            main.post {
                val wv = webView
                if (wv == null || pageWaiter !== waiter || waiter.isCompleted) {
                    if (cont.isActive) cont.resume(null)
                    return@post
                }
                evaluateState(wv) { s -> if (cont.isActive) cont.resume(s) }
            }
        } ?: return
        handleState(waiter, state)
    }

    /**
     * Gizli WebView Cloudflare doğrulamasını geçemediğinde aynı kökeni görünür bir pencerede açar;
     * kullanıcı doğrulamayı tamamlayınca cf_clearance çerezi gizli WebView ile paylaşılır.
     * Pencere gösterilemezse false döner ve çağıran sessizce beklemeye devam eder.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun showVerifyDialog(origin: String, onDone: (Boolean) -> Unit): Boolean {
        val act = activityRef?.get()
        if (act == null || act.isFinishing || act.isDestroyed) return false
        main.post {
            try {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                val wv = WebView(act)
                runCatching { cm.setAcceptThirdPartyCookies(wv, true) }
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                WebViewResolver.webViewUserAgent?.let { wv.settings.userAgentString = it }
                wv.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (act.resources.displayMetrics.heightPixels * 0.7).toInt()
                )
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, finishedUrl: String?) {
                        runCatching { cm.flush() }
                    }
                }
                wv.loadUrl("$origin/")
                var answered = false
                fun answer(ok: Boolean) {
                    if (answered) return
                    answered = true
                    runCatching { wv.destroy() }
                    onDone(ok)
                }
                AlertDialog.Builder(act)
                    .setTitle("Cloudflare Doğrulaması")
                    .setMessage("Site doğrulama bekliyor. Sayfada doğrulamayı tamamlayıp Tamamlandıya basın.")
                    .setView(wv)
                    .setPositiveButton("Tamamlandı") { _, _ ->
                        runCatching { cm.flush() }
                        answer(true)
                    }
                    .setNegativeButton("İptal") { _, _ -> answer(false) }
                    .setOnCancelListener { answer(false) }
                    .show()
            } catch (e: Throwable) {
                Log.w(TAG, "Doğrulama penceresi açılamadı: ${e.message}")
                onDone(false)
            }
        }
        return true
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun createWebView(context: Context): WebView {
        val wv = WebView(context)
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        runCatching { cm.setAcceptThirdPartyCookies(wv, true) }
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.javaScriptCanOpenWindowsAutomatically = true
        wv.settings.useWideViewPort = true
        wv.settings.loadWithOverviewMode = true
        wv.settings.mediaPlaybackRequiresUserGesture = false
        // Cloudflare Turnstile doğrulaması görselleri de yükleyebilmeli; engellemek challenge'ı kilitliyordu.
        wv.settings.blockNetworkImage = false
        // Sağlayıcıların OkHttp isteklerindeki User-Agent, WebView'ın gerçek UA'sıyla aynı olsun;
        // cf_clearance çerezi UA'ya bağlıdır, farklı UA ile reddedilir.
        WebViewResolver.webViewUserAgent = wv.settings.userAgentString
        wv.addJavascriptInterface(Bridge(), BRIDGE)
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (url == null) return
                val expected = loadingOrigin ?: return
                val startedOrigin = runCatching { originOf(url) }.getOrNull() ?: return
                if (!sameSiteOrigin(startedOrigin, expected)) return
                pageStarted = true
                pageStartedAtMs = System.currentTimeMillis()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (url != null) lastSeenUrl = url
                val waiter = pageWaiter ?: return
                if (waiter.isCompleted) return
                evaluateState(view) { state -> handleState(waiter, state) }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                val url = request.url?.toString() ?: return
                val expected = loadingOrigin ?: return
                if (!request.isForMainFrame) return
                val failedOrigin = runCatching { originOf(url) }.getOrNull() ?: return
                if (sameSiteOrigin(failedOrigin, expected)) {
                    pageWaiter?.completeExceptionally(IOException("Site tarayıcıda açılamadı: ${error.description}"))
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail?): Boolean {
                Log.w(TAG, "WebView işlemi kapandı; yeniden oluşturulacak")
                if (webView === view) {
                    webView = null
                    readyOrigin = null
                    pageWaiter?.let {
                        if (!it.isCompleted) it.completeExceptionally(IOException("tarayıcı kapandı"))
                    }
                    pageWaiter = null
                    loadingOrigin = null
                }
                pending.values.forEach { it.completeExceptionally(IOException("tarayıcı kapandı")) }
                pending.clear()
                try { view.destroy() } catch (_: Throwable) {}
                return true
            }
        }
        return wv
    }

    private fun looksLikeChallengeBody(status: Int, body: String): Boolean {
        if (status != 403 && status != 503) return false
        val head = body.take(40_000).lowercase()
        return head.contains("just a moment") ||
            head.contains("bir dakika") ||
            head.contains("cf-chl-") ||
            head.contains("cf_chl") ||
            head.contains("challenges.cloudflare.com") ||
            head.contains("/cdn-cgi/challenge-platform/")
    }

    private fun sameSiteOrigin(a: String, b: String): Boolean {
        val ua = runCatching { URI(a).host?.lowercase()?.removePrefix("www.") }.getOrNull() ?: return false
        val ub = runCatching { URI(b).host?.lowercase()?.removePrefix("www.") }.getOrNull() ?: return false
        return ua == ub
    }

    private fun originOf(url: String): String {
        val u = URI(url)
        val port = if (u.port == -1) "" else ":${u.port}"
        return "${u.scheme}://${u.host}$port"
    }

    private val FORBIDDEN_HEADERS = setOf(
        "user-agent", "referer", "origin", "cookie", "host", "accept-encoding", "connection", "content-length",
    )

    // Challenge tespiti başlıkla sınırlı kalmasın: yerelleştirilmiş başlıklar ve CF'nin DOM işaretleri birlikte kontrol edilir.
    private const val PAGE_STATE_JS = """(function(){
  try {
    var t = (document.title || '').trim();
    var u = location.href;
    var body = document.body ? (document.body.innerText || '') : '';
    var sel = '#challenge-form, #challenge-stage, #challenge-running, #cf-challenge-running, #cf-please-wait, #challenge-error-text, .cf-browser-verification';
    var c = !!document.querySelector(sel);
    if (!c) {
      var probe = (t + ' ' + body.slice(0, 600)).toLowerCase();
      c = probe.indexOf('just a moment') >= 0 || probe.indexOf('bir dakika') >= 0 ||
          probe.indexOf('attention required') >= 0 || probe.indexOf('güvenlik taraması') >= 0 ||
          probe.indexOf('checking your browser') >= 0 || probe.indexOf('verify you are human') >= 0 ||
          probe.indexOf('insan olduğunuzu doğrulayın') >= 0;
    }
    return JSON.stringify({t: t, u: u, c: c, rs: document.readyState || ''});
  } catch (e) {
    return JSON.stringify({t: '', u: '', c: true, rs: ''});
  }
})()"""
}
