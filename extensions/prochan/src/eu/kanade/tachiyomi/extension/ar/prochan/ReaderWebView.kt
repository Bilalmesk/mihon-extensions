package eu.kanade.tachiyomi.extension.ar.prochan

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Lets the site's own reader pass its Cloudflare Turnstile check for chapters
 * that the plain HTTP reader rejects.
 *
 * The reader is loaded offscreen, scrolled like a person would, and its
 * successful `/chapter-deferred-media/` response is captured. The response is
 * the same deferred JSON the web route returns, so the rest of the source keeps
 * using the existing map-token path.
 */
internal object ReaderWebView {

    private const val TAG = "ProChanReader"
    private const val TIMEOUT_SECONDS = 60L
    private const val DEFERRED_PATH = "/chapter-deferred-media/"

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun fetchDeferred(source: ProChan, chapterUrl: String): JSONObject? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val context = applicationContext() ?: return null

        val result = AtomicReference<JSONObject?>(null)
        val done = CountDownLatch(1)
        var webView: WebView? = null

        mainHandler.post {
            try {
                val view = createWebView(context, source, chapterUrl, result, done)
                webView = view
                view.loadUrl(chapterUrl)
            } catch (e: Throwable) {
                Log.d(TAG, "Could not open the reader: ${e.message}")
                done.countDown()
            }
        }

        val captured = try {
            done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        mainHandler.post {
            runCatching {
                webView?.stopLoading()
                webView?.webViewClient = WebViewClient()
                webView?.destroy()
            }
        }
        return if (captured) result.get() else null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(
        context: Context,
        source: ProChan,
        chapterUrl: String,
        result: AtomicReference<JSONObject?>,
        done: CountDownLatch,
    ): WebView {
        val view = WebView(context)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            blockNetworkImage = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }

        // An unattached WebView has no size, so the reader's IntersectionObserver
        // would never see its image rows.
        val metrics = context.resources.displayMetrics
        view.layoutParams = android.view.ViewGroup.LayoutParams(metrics.widthPixels, metrics.heightPixels)
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, android.view.View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, metrics.widthPixels, metrics.heightPixels)

        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                webView: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                if (request == null || request.method != "GET") return null
                val url = request.url ?: return null
                if (url.host != "procomic.pro" || !url.path.orEmpty().startsWith(DEFERRED_PATH)) return null
                val headers = request.requestHeaders
                val token = headers.entries
                    .firstOrNull { it.key.equals("x-turnstile-token", true) }
                    ?.value
                    .orEmpty()
                if (token.isBlank()) return null

                val response = try {
                    replay(source, url.toString(), headers)
                } catch (e: Throwable) {
                    Log.d(TAG, "Deferred replay failed: ${e.message}")
                    null
                } ?: return null

                if (response.first != 200) {
                    Log.d(TAG, "Deferred replay HTTP ${response.first}")
                    return null
                }
                val json = runCatching { JSONObject(response.second) }.getOrNull() ?: return null
                if (!json.optBoolean("success", false) && json.optJSONObject("data") == null) return null

                result.set(json)
                done.countDown()
                return WebResourceResponse(
                    "application/json",
                    "utf-8",
                    response.first,
                    "OK",
                    mapOf(
                        "Access-Control-Allow-Origin" to "https://procomic.pro",
                        "Cache-Control" to "no-store",
                    ),
                    ByteArrayInputStream(response.second.toByteArray(Charsets.UTF_8)),
                )
            }

            override fun onPageFinished(webView: WebView?, url: String?) {
                super.onPageFinished(webView, url)
                // The reader only asks for the protected pages after the first
                // image rows scroll into view.
                webView ?: return
                val script = """
                    (function () {
                      let y = 0;
                      const step = function () {
                        y += Math.max(400, window.innerHeight * 0.85);
                        window.scrollTo(0, y);
                        if (y < document.body.scrollHeight + window.innerHeight) {
                          setTimeout(step, 650);
                        }
                      };
                      step();
                    })();
                """.trimIndent()
                mainHandler.postDelayed({ runCatching { webView.evaluateJavascript(script, null) } }, 1500)
                mainHandler.postDelayed({ runCatching { webView.evaluateJavascript(script, null) } }, 5000)
                mainHandler.postDelayed({ runCatching { webView.evaluateJavascript(script, null) } }, 9000)
            }
        }

        return view
    }

    private fun replay(
        source: ProChan,
        url: String,
        headers: Map<String, String>,
    ): Pair<Int, String>? {
        val builder = Request.Builder().url(url)
        for ((name, value) in headers) {
            when {
                name.equals("Host", true) -> Unit
                name.equals("Content-Length", true) -> Unit
                name.equals("Connection", true) -> Unit
                name.equals("Accept-Encoding", true) -> Unit
                else -> builder.header(name, value)
            }
        }
        val cookie = CookieManager.getInstance().getCookie(url)
        if (!cookie.isNullOrBlank() && headers.keys.none { it.equals("Cookie", true) }) {
            builder.header("Cookie", cookie)
        }
        source.client.newCall(builder.build()).execute().use { response ->
            return response.code to response.body.string()
        }
    }

    private fun applicationContext(): Context? {
        val fromActivityThread = runCatching {
            val clazz = Class.forName("android.app.ActivityThread")
            clazz.getDeclaredMethod("currentApplication").apply { isAccessible = true }.invoke(null) as? Context
        }.getOrNull()
        if (fromActivityThread != null) return fromActivityThread
        val fromAppGlobals = runCatching {
            val clazz = Class.forName("android.app.AppGlobals")
            clazz.getDeclaredMethod("getInitialApplication").apply { isAccessible = true }.invoke(null) as? Context
        }.getOrNull()
        if (fromAppGlobals != null) return fromAppGlobals
        return runCatching {
            val clazz = Class.forName("uy.kohesive.injekt.Injekt")
            val instance = clazz.getField("INSTANCE").get(null)
            val get = clazz.getMethod("get", Class::class.java)
            get.invoke(instance, android.app.Application::class.java) as? Context
        }.getOrNull()
    }
}
