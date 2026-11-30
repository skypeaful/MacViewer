package io.github.whooslizi.androidviewer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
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
                    TextButton(onClick = { host.copyDebugInfo(context) }) {
                        Text("Debug")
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
    private val consoleLogs = mutableListOf<String>()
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
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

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
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            userAgentString = DESKTOP_USER_AGENT
        }
        webView.addJavascriptInterface(CaptchaBridge { name, secondArg ->
            handler.post {
                if (name.equals("FromJS_CaptchaCorrect", ignoreCase = true) &&
                    isTrusted(Uri.parse(webView.url ?: ""))
                ) {
                    accept(secondArg)
                }
            }
        }, BRIDGE_NAME)

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                val entry = "[${consoleMessage.messageLevel()}] L${consoleMessage.lineNumber()}: ${consoleMessage.message()}"
                if (consoleLogs.size >= 30) consoleLogs.removeAt(0)
                consoleLogs.add(entry)
                return super.onConsoleMessage(consoleMessage)
            }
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
                    view.evaluateJavascript(EXTERNAL_PROXY_JS, null)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (isTrusted(Uri.parse(url))) {
                    isLoading = false
                    onLoading(false)
                    onError("")
                    CookieManager.getInstance().flush()
                    view.evaluateJavascript(EXTERNAL_PROXY_JS, null)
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

        webView.loadUrl(pageUrl)
        handler.postDelayed(poll, 1000)
    }

    fun copyDebugInfo(context: Context) {
        webView.evaluateJavascript(DEBUG_DUMP_JS) { raw ->
            val domInfo = runCatching { JSONTokener(raw ?: "\"\"").nextValue() as? String }.getOrNull().orEmpty()
            val report = buildString {
                appendLine("=== CONSOLE LOGS ===")
                if (consoleLogs.isEmpty()) appendLine("(none)") else consoleLogs.forEach { appendLine(it) }
                appendLine("=== SCRIPT & HIDDEN INPUTS ===")
                appendLine(domInfo)
            }
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("captcha-debug", report))
            Toast.makeText(context, "Đã copy Script & Log vào Clipboard", Toast.LENGTH_SHORT).show()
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
        CookieManager.getInstance().flush()
        webView.loadUrl(pageUrl)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        handler.removeCallbacks(poll)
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
        return (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
            (host == "ultraviewer.net" || host.endsWith(".ultraviewer.net"))
    }

    private class CaptchaBridge(private val deliver: (String, String) -> Unit) {
        @JavascriptInterface
        fun postMessage(name: String?, secondArgument: String?) {
            deliver(name.orEmpty(), secondArgument.orEmpty())
        }
    }

    private companion object {
        const val BRIDGE_NAME = "avSecurityCheck"
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        val EXTERNAL_PROXY_JS = """
            (function () {
                var dispatch = function (name, args) {
                    try {
                        var second = args.length >= 2 ? String(args[1]) : (args.length === 1 ? String(args[0]) : '');
                        window.$BRIDGE_NAME.postMessage(String(name), second);
                    } catch (e) {}
                };
                var handler = function () { dispatch('FromJS_CaptchaCorrect', arguments); };
                try {
                    if (window.external && typeof window.external === 'object') {
                        window.external.FromJS_CaptchaCorrect = handler;
                        window.external.fromJS_CaptchaCorrect = handler;
                        return;
                    }
                } catch (e) {}
                try {
                    window.external = { FromJS_CaptchaCorrect: handler, fromJS_CaptchaCorrect: handler };
                } catch (e2) {}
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

        val DEBUG_DUMP_JS = """
            (function () {
                var hiddens = Array.prototype.map.call(document.querySelectorAll('input[type="hidden"]'), function (e) {
                    return (e.id ? '#' + e.id : '') + '[' + e.name + ']=' + e.value;
                });
                var scripts = Array.prototype.map.call(document.querySelectorAll('script'), function (s) {
                    return s.src ? ('SRC:' + s.src) : s.textContent;
                });
                return JSON.stringify({ hiddenInputs: hiddens, scripts: scripts }, null, 2);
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
