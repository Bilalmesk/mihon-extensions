package eu.kanade.tachiyomi.extension.ar.mangacool

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Loads a chapter page in an offscreen WebView so the site's own JavaScript
 * can pass its Cloudflare challenge. The rendered image URLs and the WebView
 * cookies are returned to the source for normal reading and downloads.
 */
internal object ChallengeWebView {

    private const val TAG = "MangaCoolWeb"
    private const val TIMEOUT_SECONDS = 75L
    private const val POLL_MS = 1500L
    private const val STABLE_POLLS = 3
    private const val MAX_POLLS = 50

    data class Result(
        val images: List<String>,
        val cookie: String,
        val imageCookie: String,
    )

    fun loadPages(
        chapterUrl: String,
        imageSelector: String,
        userAgent: String,
        minImages: Int,
        minElapsedMs: Long = 0L,
        stablePollsRequired: Int = STABLE_POLLS,
        maxWaitMs: Long = 45_000L,
    ): Result? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val context = applicationContext() ?: return null

        val result = AtomicReference<Result?>(null)
        val done = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        var webView: WebView? = null

        fun finish() {
            if (!finished.compareAndSet(false, true)) return
            val images = result.get()?.images.orEmpty()
            val cookie = runCatching { CookieManager.getInstance().getCookie(chapterUrl) }
                .getOrNull()
                .orEmpty()
            val imageCookie = images.firstOrNull()?.let { imageUrl ->
                runCatching { CookieManager.getInstance().getCookie(imageUrl) }.getOrNull()
            }.orEmpty()
            result.set(Result(images, cookie, imageCookie))
            done.countDown()
        }

        handler.post {
            try {
                val view = create(
                    context = context,
                    chapterUrl = chapterUrl,
                    selector = imageSelector,
                    userAgent = userAgent,
                    minImages = minImages,
                    minElapsedMs = minElapsedMs,
                    stablePollsRequired = stablePollsRequired,
                    maxWaitMs = maxWaitMs,
                    result = result,
                    finished = finished,
                    finish = ::finish,
                    handler = handler,
                )
                webView = view
                view.loadUrl(chapterUrl)
            } catch (e: Throwable) {
                Log.d(TAG, "Could not open WebView: ${e.message}")
                finish()
            }
        }

        try {
            done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }

        handler.post {
            runCatching {
                webView?.stopLoading()
                webView?.webViewClient = WebViewClient()
                webView?.destroy()
            }
        }

        val loaded = result.get()
        if (loaded == null || loaded.images.isEmpty()) {
            Log.d(TAG, "No images captured for $chapterUrl")
            return null
        }
        return loaded
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(
        context: Context,
        chapterUrl: String,
        selector: String,
        userAgent: String,
        minImages: Int,
        minElapsedMs: Long,
        stablePollsRequired: Int,
        maxWaitMs: Long,
        result: AtomicReference<Result?>,
        finished: AtomicBoolean,
        finish: () -> Unit,
        handler: Handler,
    ): WebView {
        val view = WebView(context)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            blockNetworkImage = true
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = userAgent
            mediaPlaybackRequiresUserGesture = false
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }

        // An unattached WebView has no size, so lazy/scrolling readers would
        // never consider their image rows visible.
        val metrics = context.resources.displayMetrics
        view.layoutParams = ViewGroup.LayoutParams(metrics.widthPixels, metrics.heightPixels)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, metrics.widthPixels, metrics.heightPixels)

        var lastCount = -1
        var stablePolls = 0
        var attempts = 0
        val pollStart = System.currentTimeMillis()
        var firstImageAt = 0L

        fun poll() {
            if (finished.get()) return
            val script = """
                (function () {
                  try { window.scrollBy(0, Math.max(600, window.innerHeight * 0.85)); } catch (e) {}
                  var nodes = document.querySelectorAll('$selector');
                  var urls = [];
                  for (var i = 0; i < nodes.length; i++) {
                    var n = nodes[i];
                    var u = n.currentSrc || n.src || n.getAttribute('data-url') || n.getAttribute('data-src') || '';
                    if (!u || u.indexOf('data:') === 0) continue;
                    if (urls.indexOf(u) === -1) urls.push(u);
                  }
                  return JSON.stringify({
                    urls: urls,
                    count: nodes.length,
                    title: document.title || ''
                  });
                })();
            """.trimIndent()

            view.evaluateJavascript(script) { value ->
                if (finished.get() || value == null) return@evaluateJavascript
                val json = runCatching {
                    when (val parsed = JSONTokener(value).nextValue()) {
                        is String -> JSONObject(parsed)
                        is JSONObject -> parsed
                        else -> null
                    }
                }.getOrNull()

                if (json != null) {
                    val urls = json.optJSONArray("urls").toStringList()
                    if (urls.isNotEmpty()) {
                        result.set(Result(urls, "", ""))
                    }

                    val count = json.optInt("count", 0)
                    if (count == lastCount && count > 0) stablePolls++ else stablePolls = 0
                    lastCount = count

                    val title = json.optString("title")
                    Log.d(TAG, "poll=$attempts count=$count urls=${urls.size} title=$title")

                    val now = System.currentTimeMillis()
                    if (urls.isNotEmpty() && firstImageAt == 0L) firstImageAt = now
                    val elapsed = now - pollStart
                    val partialTimeout =
                        firstImageAt > 0L && now - firstImageAt >= maxWaitMs && urls.isNotEmpty()

                    if (urls.size >= minImages &&
                        ((stablePolls >= stablePollsRequired && elapsed >= minElapsedMs) || partialTimeout)
                    ) {
                        finish()
                        return@evaluateJavascript
                    }
                }

                attempts++
                if (attempts < MAX_POLLS && !finished.get()) {
                    handler.postDelayed({ runCatching { poll() } }, POLL_MS)
                }
            }
        }

        var pollStarted = false
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(webView: WebView?, url: String?) {
                super.onPageFinished(webView, url)
                if (pollStarted) return
                pollStarted = true
                handler.postDelayed({ runCatching { poll() } }, 1500)
            }

            override fun onReceivedError(
                webView: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                super.onReceivedError(webView, request, error)
                if (request?.isForMainFrame == true) {
                    Log.d(TAG, "main frame error ${error?.errorCode}: ${error?.description}")
                }
            }
        }

        return view
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val values = mutableListOf<String>()
        for (index in 0 until length()) {
            val value = optString(index).trim()
            if (value.isNotEmpty() && !value.startsWith("data:")) {
                values.add(value)
            }
        }
        return values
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
