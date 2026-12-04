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
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Dilar rejects OkHttp's TLS fingerprint with a 403, while its own
 * Chromium-based clients pass. API calls therefore run inside an offscreen
 * WebView, which is also what makes the reader work.
 */
internal object ApiWebView {

    private const val TAG = "DilarApi"
    private const val TIMEOUT_SECONDS = 45L
    private const val POLL_MS = 700L
    private const val MAX_POLLS = 50
    private const val WARMUP_URL = "https://dilar.tube/api/rankings"

    fun get(url: String): String? = load(url, null)

    fun post(url: String, body: String): String? = load(url, body)

    private fun load(url: String, postBody: String?): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.d(TAG, "Refusing to block the main thread for $url")
            return null
        }
        val context = applicationContext() ?: run {
            Log.d(TAG, "No application context")
            return null
        }

        val result = AtomicReference<String?>(null)
        val error = AtomicReference<String?>(null)
        val done = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())
        var webView: WebView? = null

        fun complete(value: String?, reason: String? = null) {
            if (!finished.compareAndSet(false, true)) return
            result.set(value)
            error.set(reason)
            done.countDown()
        }

        handler.post {
            try {
                val view = create(context, url, postBody, finished, ::complete, handler)
                webView = view
                // A POST warms up on a same-origin JSON page to prove the
                // security check passed; a GET loads its own URL directly.
                view.loadUrl(if (postBody == null) url else WARMUP_URL)
            } catch (t: Throwable) {
                Log.d(TAG, "WebView failed: ${t.message}")
                complete(null, "init: ${t.message}")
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

        val value = result.get()
        if (value.isNullOrBlank()) {
            Log.d(TAG, "No JSON for $url (${error.get() ?: "timeout"})")
            return null
        }
        return value
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(
        context: Context,
        url: String,
        postBody: String?,
        finished: AtomicBoolean,
        complete: (String?, String?) -> Unit,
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
            // The default WebView UA carries "; wv", which Cloudflare treats as a bot.
            userAgentString = DILAR_USER_AGENT
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }

        val metrics = context.resources.displayMetrics
        view.layoutParams = ViewGroup.LayoutParams(metrics.widthPixels, metrics.heightPixels)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, metrics.widthPixels, metrics.heightPixels)

        var attempts = 0
        var injectStarted = false

        fun pollText() {
            if (finished.get()) return
            attempts++
            view.evaluateJavascript(
                "(function(){try{return document.body?document.body.innerText:'';}catch(e){return '';}})()",
            ) { value ->
                if (finished.get()) return@evaluateJavascript
                val text = runCatching { JSONTokener(value).nextValue() as? String }
                    .getOrNull()
                    .orEmpty()
                val trimmed = text.trimStart()
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    complete(text, null)
                } else if (attempts >= MAX_POLLS) {
                    complete(null, "page: ${text.take(180).replace("\n", " ")}")
                } else {
                    handler.postDelayed({ runCatching { pollText() } }, POLL_MS)
                }
            }
        }

        fun pollResult() {
            if (finished.get()) return
            attempts++
            view.evaluateJavascript("window.__dilarResult || null") { value ->
                if (finished.get()) return@evaluateJavascript
                val text = runCatching { JSONTokener(value).nextValue() as? String }.getOrNull()
                when {
                    text == null -> if (attempts >= MAX_POLLS) {
                        complete(null, "fetch timeout")
                    } else {
                        handler.postDelayed({ runCatching { pollResult() } }, POLL_MS)
                    }
                    text.startsWith("ERR:") -> complete(null, text)
                    else -> complete(text, null)
                }
            }
        }

        fun injectPost() {
            if (injectStarted || finished.get()) return
            injectStarted = true
            attempts = 0
            val script = """
                window.__dilarResult = null;
                fetch(${JSONObject.quote(url)}, {
                  method: 'POST',
                  headers: {
                    'Content-Type': 'application/json',
                    'Accept': '*/*'
                  },
                  credentials: 'same-origin',
                  body: ${JSONObject.quote(postBody.orEmpty())}
                }).then(function (r) { return r.text(); })
                  .then(function (t) { window.__dilarResult = t; })
                  .catch(function (e) { window.__dilarResult = 'ERR:' + e; });
            """.trimIndent()
            view.evaluateJavascript(script, null)
            handler.postDelayed({ runCatching { pollResult() } }, 400)
        }

        // With a POST body, wait for the warm-up JSON to prove the challenge
        // passed, then fetch from that same origin. A GET reads the page.
        fun pollReady() {
            if (finished.get()) return
            attempts++
            view.evaluateJavascript(
                "(function(){try{return document.body?document.body.innerText:'';}catch(e){return '';}})()",
            ) { value ->
                if (finished.get()) return@evaluateJavascript
                val text = runCatching { JSONTokener(value).nextValue() as? String }
                    .getOrNull()
                    .orEmpty()
                val trimmed = text.trimStart()
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    injectPost()
                } else if (attempts >= MAX_POLLS) {
                    complete(null, "warmup: ${text.take(180).replace("\n", " ")}")
                } else {
                    handler.postDelayed({ runCatching { pollReady() } }, POLL_MS)
                }
            }
        }

        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(webView: WebView?, pageUrl: String?) {
                super.onPageFinished(webView, pageUrl)
                if (finished.get()) return
                if (postBody == null) {
                    if (attempts == 0) {
                        handler.postDelayed({ runCatching { pollText() } }, 600)
                    }
                } else if (!injectStarted && attempts == 0) {
                    handler.postDelayed({ runCatching { pollReady() } }, 600)
                }
            }

            override fun onReceivedError(
                webView: WebView?,
                request: WebResourceRequest?,
                webError: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true && !finished.get()) {
                    complete(null, "http: ${webError?.description}")
                }
            }
        }

        return view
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
