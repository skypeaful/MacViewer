package io.github.whooslizi.androidviewer

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONTokener
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Parameters received in UltraViewer command 60. */
data class SecurityCheckChallenge(val esc: String, val extra: String) {
    fun pageUrl(language: String): String = Uri.parse("https://www.ultraviewer.net/api/enter_captcha.aspx")
        .buildUpon()
        .appendQueryParameter("lang", language)
        .appendQueryParameter("version", CLIENT_VERSION)
        .appendQueryParameter("extra", extra)
        .appendQueryParameter("esc", esc)
        .build().toString()

    companion object {
        private const val FAILURE_MARKER = "UV_SECURITY_CHECK:"
        private const val CLIENT_VERSION = "6.6.133"

        fun fromFailure(reason: String): SecurityCheckChallenge? {
            val start = reason.indexOf(FAILURE_MARKER)
            if (start < 0) return null
            val fields = reason.substring(start + FAILURE_MARKER.length).substringBefore('\n').split(':', limit = 2)
            if (fields.size != 2) return null
            return runCatching {
                val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
                SecurityCheckChallenge(
                    String(Base64.decode(fields[0], flags), StandardCharsets.UTF_8),
                    String(Base64.decode(fields[1], flags), StandardCharsets.UTF_8),
                )
            }.getOrNull()
        }

        fun validAnswer(value: String): String? = value.takeIf {
            it.isNotEmpty() && it.toByteArray(StandardCharsets.UTF_8).size <= 4096 &&
                it.all { c -> c.code in 32..126 && c != ':' }
        }
    }
}

@Composable
fun SecurityCheckDialog(
    challenge: SecurityCheckChallenge,
    onVerified: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val selectedLanguage = AppLanguage.get(context)
    val deviceLanguage = context.resources.configuration.locales[0].language
    val lang = if ((selectedLanguage.ifBlank { deviceLanguage }).lowercase(Locale.ROOT).startsWith("vi")) "vi" else "en"
    val pageUrl = remember(challenge, lang) { challenge.pageUrl(lang) }
    var loading by remember(pageUrl) { mutableStateOf(true) }
    var pageError by remember(pageUrl) { mutableStateOf<String?>(null) }
    val latestOnVerified by rememberUpdatedState(onVerified)

    val host = remember(pageUrl) {
        SecurityCheckWebViewHost(
            context = context,
            pageUrl = pageUrl,
            onLoading = { loading = it },
            onError = { pageError = it },
            onAnswer = { latestOnVerified(it) },
            errorText = context.getString(R.string.security_check_page_error),
        )
    }
    DisposableEffect(host) { onDispose { host.destroy() } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.92f).widthIn(max = 640.dp).padding(12.dp),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(context.getString(R.string.security_check_title), style = MaterialTheme.typography.titleLarge)
                Text(context.getString(R.string.security_check_message), style = MaterialTheme.typography.bodyMedium)
                Box(Modifier.fillMaxWidth().weight(1f).heightIn(min = 280.dp)) {
                    AndroidView(factory = { host.webView }, modifier = Modifier.matchParentSize())
                    if (loading && pageError == null) {
                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                    if (!pageError.isNullOrEmpty()) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)) {
                            Column(
                                Modifier.fillMaxSize().padding(20.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(pageError!!, style = MaterialTheme.typography.bodyMedium)
                                OutlinedButton(onClick = host::reload, modifier = Modifier.padding(top = 12.dp)) {
                                    Text(context.getString(R.string.security_check_reload))
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = host::reload) {
                        Text(context.getString(R.string.security_check_reload))
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text(context.getString(R.string.security_check_cancel))
                    }
                }
            }
        }
    }
}

private class SecurityCheckWebViewHost(
    context: Context,
    private val pageUrl: String,
    private val onLoading: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val onAnswer: (String) -> Unit,
    private val errorText: String,
) {
    val webView = WebView(context)
    private val handler = Handler(Looper.getMainLooper())
    private var scriptHandler: ScriptHandler? = null
    private var answerSent = false
    private var destroyed = false
    private var isLoading = true

    private val poll = object : Runnable {
        override fun run() {
            if (destroyed) return
            readPage()
            handler.postDelayed(this, 1000)
        }
    }

    init {
        webView.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadsImagesAutomatically = true
            blockNetworkImage = false
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
        }

        webView.addJavascriptInterface(CaptchaBridge { name, argsJson ->
            handler.post {
                if (destroyed || answerSent) return@post
                if (!name.equals("FromJS_CaptchaCorrect", ignoreCase = true)) return@post
                if (!isTrusted(Uri.parse(webView.url ?: ""))) return@post
                val token = runCatching {
                    val arr = JSONArray(argsJson)
                    if (arr.length() >= 2) arr.optString(1) else arr.optString(0)
                }.getOrNull().orEmpty()
                if (token.isNotEmpty()) accept(token)
            }
        }, BRIDGE_NAME)

        // Exact Android equivalent of webkit6::UserScript(..., AllFrames, Start)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                webView,
                BRIDGE_JS,
                setOf("*"),
            )
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                if (isTrusted(request.url)) return false
                onError(errorText)
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (!isTrusted(Uri.parse(url))) {
                    isLoading = false
                    onError(errorText)
                    view.stopLoading()
                } else {
                    isLoading = true
                    onLoading(true)
                    if (scriptHandler == null) {
                        view.evaluateJavascript(BRIDGE_JS, null)
                    }
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (isTrusted(Uri.parse(url))) {
                    isLoading = false
                    onLoading(false)
                    onError("")
                    CookieManager.getInstance().flush()
                    view.evaluateJavascript(FIX_LAYOUT_JS, null)
                    readPage()
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    isLoading = false
                    onLoading(false)
                    onError(errorText)
                }
            }
        }

        startFreshSessionAndLoad()
        handler.postDelayed(poll, 1000)
    }

    private fun startFreshSessionAndLoad() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)
        cookieManager.removeAllCookies {
            handler.post {
                if (destroyed) return@post
                cookieManager.flush()
                webView.clearCache(true)
                webView.loadUrl(pageUrl)
            }
        }
    }

    private fun readPage() {
        if (destroyed || answerSent || isLoading) return
        if (!isTrusted(Uri.parse(webView.url ?: ""))) return
        webView.evaluateJavascript(EXTRACT_ANSWER_JS) { raw ->
            val answer = runCatching { JSONTokener(raw ?: "\"\"").nextValue() as? String }.getOrNull()
            if (!answer.isNullOrEmpty()) accept(answer)
        }
    }

    fun reload() {
        if (destroyed) return
        answerSent = false
        isLoading = true
        onError("")
        onLoading(true)
        startFreshSessionAndLoad()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        handler.removeCallbacks(poll)
        scriptHandler?.remove()
        scriptHandler = null
        webView.stopLoading()
        webView.removeJavascriptInterface(BRIDGE_NAME)
        webView.webChromeClient = null
        webView.webViewClient = WebViewClient()
        webView.removeAllViews()
        webView.destroy()
    }

    private fun accept(rawAnswer: String) {
        if (answerSent || destroyed) return
        val answer = SecurityCheckChallenge.validAnswer(rawAnswer.trim()) ?: return
        answerSent = true
        handler.removeCallbacks(poll)
        onAnswer(answer)
    }

    private fun isTrusted(uri: Uri): Boolean {
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return uri.scheme.equals("https", true) && (host == "ultraviewer.net" || host.endsWith(".ultraviewer.net"))
    }

    private class CaptchaBridge(private val deliver: (String, String) -> Unit) {
        @JavascriptInterface
        fun postMessage(name: String?, argsJson: String?) {
            deliver(name.orEmpty(), argsJson.orEmpty())
        }
    }

    private companion object {
        const val BRIDGE_NAME = "avSecurityCheck"

        val BRIDGE_JS = """
            (function () {
                var post = function (name, args) {
                    try {
                        var list = Array.prototype.map.call(args, function (a) { return a == null ? "" : String(a); });
                        window.$BRIDGE_NAME.postMessage(String(name), JSON.stringify(list));
                    } catch (e) {}
                };
                var external = new Proxy({}, {
                    get: function (_, name) {
                        if (typeof name !== "string" || name === "then") return undefined;
                        return function () { post(name, arguments); };
                    },
                    has: function () { return true; }
                });
                try { Object.defineProperty(window, "external", { value: external, configurable: true }); }
                catch (e) { try { window.external = external; } catch (e2) {} }
                try { delete String.prototype.includes; } catch (e) {}
                try {
                    if (typeof String.prototype.includes !== "undefined") {
                        Object.defineProperty(String.prototype, "includes", {
                            value: undefined,
                            writable: true,
                            configurable: true
                        });
                    }
                } catch (e) {}
            })();
        """.trimIndent()

        val EXTRACT_ANSWER_JS = """
            (function () {
                function extractFromDoc(doc) {
                    if (!doc || !doc.documentElement) return '';
                    var html = doc.documentElement.outerHTML || '';
                    var marker = '//captcha_correct::';
                    var at = html.indexOf(marker);
                    if (at < 0) return '';
                    var rest = html.substring(at + marker.length);
                    var split = rest.indexOf('::');
                    if (split < 0) return '';
                    var answer = rest.substring(split + 2);
                    var end = answer.indexOf('||');
                    if (end >= 0) answer = answer.substring(0, end);
                    return answer.trim();
                }
                var ans = extractFromDoc(document);
                if (ans) return ans;
                var frames = document.querySelectorAll('iframe');
                for (var i = 0; i < frames.length; i++) {
                    try {
                        ans = extractFromDoc(frames[i].contentDocument);
                        if (ans) return ans;
                    } catch (e) {}
                }
                return '';
            })();
        """.trimIndent()

        val FIX_LAYOUT_JS = """
            (function () {
                var style = document.getElementById('av-fix-layout');
                if (!style) {
                    style = document.createElement('style');
                    style.id = 'av-fix-layout';
                    style.textContent =
                        'html, body { margin: 0 !important; padding: 12px 8px !important; height: auto !important; min-height: 0 !important; display: block !important; overflow: auto !important; } ' +
                        'body > * { position: static !important; top: auto !important; left: auto !important; transform: none !important; margin-top: 8px !important; max-width: 100% !important; } ' +
                        'img { max-width: 100% !important; height: auto !important; display: block !important; margin: 8px auto !important; }';
                    document.head.appendChild(style);
                }
                window.scrollTo(0, 0);
                setTimeout(function () { window.scrollTo(0, 0); }, 150);
            })();
        """.trimIndent()
    }
}
