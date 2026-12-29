package com.personalrepo.shared

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.lagradost.cloudstream3.network.WebViewResolver

/** SharedPreferences tabanlı kalıcı depo: son doğrulanmış yapılandırma uygulama yeniden açılsa da korunur. */
class PrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    override fun remove(key: String) { prefs.edit().remove(key).apply() }
}

/** Eklenti başına tek bir [SourceResolver]. Plugin.load() içinde [init] çağrılır. */
object SourcesRuntime {
    @Volatile
    private var instance: SourceResolver? = null

    fun init(context: Context, configUrl: String) {
        if (instance != null) return
        synchronized(this) {
            if (instance != null) return
            val prefs = context.applicationContext.getSharedPreferences("personal_repo_sources", Context.MODE_PRIVATE)
            instance = SourceResolver(
                configUrl = configUrl,
                http = UrlConnectionFetcher(),
                store = PrefsStore(prefs),
                log = { Log.d("PersonalRepo", it) },
            )
        }
    }

    val resolver: SourceResolver
        get() = instance ?: throw IllegalStateException("SourcesRuntime.init() çağrılmadı")
}

/** Eklenti ayarları: kaynak durumunu gösterir, "Yenile" ile önbelleği geçersiz kılıp yeniden çeker. */
object SourcesDialog {
    fun show(context: Context, specs: List<SourceSpec>, force: Boolean = false, versionLabel: String? = null) {
        // Ayarlar ekranının Activity bağlamı görünür doğrulama penceresi için kullanılır.
        BrowserFetcher.init(context)
        val ui = Handler(Looper.getMainLooper())
        ui.post {
            Toast.makeText(
                context,
                if (force) "Yapılandırma yeniden indiriliyor…" else "Kaynaklar kontrol ediliyor…",
                Toast.LENGTH_SHORT,
            ).show()
        }
        Thread {
            val results = specs.map { spec ->
                spec to try {
                    SourcesRuntime.resolver.resolve(spec, forceRefresh = force)
                } catch (e: Exception) {
                    null
                }
            }
            val lines = results.map { (spec, r) ->
                val head = "• ${spec.displayName}"
                if (r == null) "$head\n  hata: çözümleyici başlatılamadı"
                else "$head\n  adres: ${r.baseUrl ?: "yok"}\n  durum: ${r.origin}\n  ${r.message}"
            }
            val firstUrl = results.firstOrNull()?.second?.baseUrl
            ui.post {
                try {
                    AlertDialog.Builder(context)
                        .setTitle(if (versionLabel != null) "Kaynak durumu · $versionLabel" else "Kaynak durumu")
                        .setMessage(
                            (listOfNotNull(versionLabel?.let { "Eklenti sürümü: $it" }) + lines).joinToString("\n\n")
                        )
                        .setPositiveButton("Yenile") { _, _ -> show(context, specs, force = true, versionLabel = versionLabel) }
                        .apply {
                            if (!firstUrl.isNullOrBlank()) {
                                setNeutralButton("Doğrula (WebView)") { _, _ ->
                                    openVerifyWebView(context, firstUrl)
                                }
                            }
                        }
                        .setNegativeButton("Kapat", null)
                        .show()
                } catch (e: Exception) {
                    Log.w("PersonalRepo", "Ayar penceresi gösterilemedi: ${e.message}")
                }
            }
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openVerifyWebView(context: Context, url: String) {
        try {
            val wv = WebView(context)
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            runCatching { cm.setAcceptThirdPartyCookies(wv, true) }
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            WebViewResolver.webViewUserAgent?.let { wv.settings.userAgentString = it }
            wv.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.7).toInt()
            )
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, finishedUrl: String?) {
                    runCatching { cm.flush() }
                }
            }
            wv.loadUrl(url)

            AlertDialog.Builder(context)
                .setTitle("Cloudflare Doğrulaması")
                .setView(wv)
                .setPositiveButton("Tamamlandı") { _, _ ->
                    runCatching {
                        cm.flush()
                        wv.destroy()
                    }
                    Toast.makeText(context, "Oturum çerezleri kaydedildi", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("İptal") { _, _ ->
                    runCatching { wv.destroy() }
                }
                .show()
        } catch (e: Exception) {
            Log.w("PersonalRepo", "Doğrulama WebView açılamadı: ${e.message}")
            Toast.makeText(context, "WebView açılamadı: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
