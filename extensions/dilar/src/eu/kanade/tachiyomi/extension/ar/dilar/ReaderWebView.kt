package eu.kanade.tachiyomi.extension.ar.dilar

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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Loads a Dilar reader page in an offscreen WebView. The site decrypts pages
 * with its own JavaScript and only accepts Chromium's TLS fingerprint, so the
 * page URLs are read back from the rendered reader instead of scraping HTML.
 */
internal object ReaderWebView {

    private const val TAG = "DilarReader"
    private const val TIMEOUT_SECONDS = 75L
    private const val POLL_MS = 1200L
    private const val MAX_POLLS = 60

    private val generation = AtomicInteger(0)

    data class Result(
        val images: List<String>,
        val imageCookie: String,
    )

    fun loadPages(
        chapterUrl: String,
        userAgent: String,
        stablePollsRequired: Int = 3,
    ): Result? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val context = applicationContext() ?: return null
        val myGeneration = generation.incrementAndGet()

        val result = AtomicReference<Result?>(null)
        val done = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        var webView: WebView? = null

        fun finish() {
            if (!finished.compareAndSet(false, true)) return
            val images = result.get()?.images.orEmpty()
            val imageCookie = images.firstOrNull()?.let { imageUrl ->
                runCatching { CookieManager.getInstance().getCookie(imageUrl) }.getOrNull()
            }.orEmpty()
            result.set(Result(images, imageCookie))
            done.countDown()
        }

        handler.post {
            try {
                val view = create(
                    context = context,
                    chapterUrl = chapterUrl,
                    userAgent = userAgent,
                    stablePollsRequired = stablePollsRequired,
                    result = result,
                    finished = finished,
                    finish = ::finish,
                    handler = handler,
                    gen = myGeneration,
                )
                webView = view
                view.loadUrl(chapterUrl)
            } catch (t: Throwable) {
                Log.d(TAG, "Could not open WebView: ${t.message}")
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
            Log.d(TAG, "No pages captured for $chapterUrl")
            return null
        }
        Log.d(TAG, "Captured ${loaded.images.size} pages")
        return loaded
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(
        context: Context,
        chapterUrl: String,
        userAgent: String,
        stablePollsRequired: Int,
        result: AtomicReference<Result?>,
        finished: AtomicBoolean,
        finish: () -> Unit,
        handler: Handler,
        gen: Int,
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

        // An unattached WebView has no size, so lazy readers never consider
        // their image rows visible.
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

        fun poll() {
            if (finished.get() || gen != generation.get()) return

            val script = """
                (function () {
                  try {
                    var bodyText = document.body && document.body.innerText || '';
                    var pageMatch = bodyText.match(/صفحة\s*(\d+)\s*من\s*(\d+)/);
                    var total = pageMatch ? parseInt(pageMatch[2], 10) : 0;
                    var current = pageMatch ? parseInt(pageMatch[1], 10) : 0;

                    // Each reader page is a tall strip, so jump to the next
                    // page instead of slowly scrolling.
                    window.__dilarStep = window.__dilarStep || 0;
                    window.__dilarWait = window.__dilarWait || 0;
                    window.__dilarHave = window.__dilarHave || {};
                    if (window.__dilarHave[current]) {
                      window.__dilarStep = Math.max(window.__dilarStep, current);
                      window.__dilarWait = 0;
                    } else {
                      window.__dilarWait++;
                    }
                    if (window.__dilarWait >= 4) {
                      window.__dilarStep = Math.max(window.__dilarStep, current);
                      window.__dilarWait = 0;
                    }
                    if (total > 0) {
                      var next = Math.min(window.__dilarStep + 1, total);
                      window.scrollTo(0, document.documentElement.scrollHeight * next / total);
                    }

                    // The reader component keeps every page's URL in its React
                    // props, including pages not rendered yet.
                    var pageUrls = {};
                    var boxes = document.querySelectorAll('[data-page-state], .mpg-box, img.mpg-img');
                    for (var i = 0; i < boxes.length; i++) {
                      var box = boxes[i];
                      var fiberKey = null;
                      var keys = Object.keys(box);
                      for (var k = 0; k < keys.length; k++) {
                        if (keys[k].indexOf('__reactFiber${'$'}') === 0) { fiberKey = keys[k]; break; }
                      }
                      if (!fiberKey) continue;
                      var fiber = box[fiberKey];
                      for (var depth = 0; fiber && depth < 8; depth++) {
                        var props = fiber.memoizedProps;
                        if (props) {
                          var page = props.page;
                          var candidate = page ? (page.src || page.fallbackSrc) : null;
                          if (!candidate && typeof props.src === 'string') candidate = props.src;
                          if (candidate && candidate.indexOf('/uploads/releases/') !== -1) {
                            var index = typeof props.index === 'number' ? props.index : null;
                            if (index === null && page && typeof page.index === 'number') index = page.index;
                            if (index === null) index = Object.keys(pageUrls).length;
                            pageUrls[index] = candidate.indexOf('http') === 0 ? candidate : 'https://dilar.tube' + candidate;
                            break;
                          }
                        }
                        fiber = fiber.return;
                      }
                    }

                    var pageKeys = Object.keys(pageUrls).sort(function (a, b) { return parseInt(a, 10) - parseInt(b, 10); });
                    var urls = pageKeys.map(function (key) { return pageUrls[key]; });

                    window.__dilarHave = {};
                    for (var p = 0; p < pageKeys.length; p++) {
                      window.__dilarHave[parseInt(pageKeys[p], 10) + 1] = true;
                    }

                    return JSON.stringify({
                      urls: urls,
                      count: urls.length,
                      total: total,
                      current: current
                    });
                  } catch (e) {
                    return JSON.stringify({ urls: [], count: 0, total: 0, current: 0 });
                  }
                })();
            """.trimIndent()

            view.evaluateJavascript(script) { value ->
                if (finished.get() || gen != generation.get() || value == null) return@evaluateJavascript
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
                        result.set(Result(urls, ""))
                    }

                    val count = json.optInt("count", 0)
                    if (count == lastCount && count > 0) stablePolls++ else stablePolls = 0
                    lastCount = count

                    val total = json.optInt("total", 0)
                    val allSeen = total > 0 && urls.size >= total && stablePolls >= 2
                    val genericDone = total == 0 && stablePolls >= stablePollsRequired

                    if (urls.size >= 1 && (allSeen || genericDone)) {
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
                    Log.d(TAG, "Main frame error ${error?.errorCode}: ${error?.description}")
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
