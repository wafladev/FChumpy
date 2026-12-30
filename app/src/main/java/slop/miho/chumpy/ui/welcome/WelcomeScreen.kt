package slop.miho.chumpy.ui.welcome

import android.annotation.SuppressLint
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vauth.foxyvpn.data.AppLogger
import com.vauth.foxyvpn.data.FirefoxAccountHeaders
import com.vauth.foxyvpn.data.isUnconfirmedSession
import java.lang.ref.WeakReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import slop.miho.chumpy.ChumpyApp
import slop.miho.chumpy.R

private const val TAG = "BrowserLogin"
private const val FXA_CHANNEL_ID = "account_updates"
private const val CMD_FXA_STATUS = "fxaccounts:fxa_status"
private const val CMD_CAN_LINK_ACCOUNT = "fxaccounts:can_link_account"
private const val CMD_LOGIN = "fxaccounts:login"
private val SESSION_TOKEN_HEX = Regex("^[0-9a-f]{64}$")

private fun jsString(value: String): String = JSONObject.quote(value)

private val WEBCHANNEL_HOOK_JS = """
(function() {
  if (window.__foxyChannelHooked) return;
  window.__foxyChannelHooked = true;
  var send = function(o) {
    try {
      var host = window.location.hostname;
      if (host !== 'accounts.firefox.com' && !host.endsWith('.firefox.com')) return;
      var payload = typeof o === 'string' ? o : JSON.stringify(o);
      foxyWebChannel.onMessage(payload, window.location.href);
    } catch (e) {}
  };
  var onChannel = function(e) {
    var d = e.detail;
    if (typeof d === 'string') { try { d = JSON.parse(d); } catch (e) { return; } }
    if (d && d.message) send(d);
  };
  window.addEventListener('WebChannelMessageToChrome', onChannel);
  document.addEventListener('WebChannelMessageToChrome', onChannel);
  window.__foxyReply = function(id, messageId, command, data) {
    var detail = { id: id, message: { messageId: messageId, command: command, data: data } };
    window.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
    document.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
  };
})();
""".trimIndent()

/** Captures the Firefox Account session token from the in-app sign-in page. */
internal class WebChannelBridge(
    webView: WebView,
    private val onSessionToken: (String) -> Unit,
) {
    private val webViewRef = WeakReference(webView)
    @Volatile
    private var lastSessionToken: String? = null

    @JavascriptInterface
    fun onMessage(payload: String) {
        onMessage(payload, "https://accounts.firefox.com")
    }

    @JavascriptInterface
    fun onMessage(payload: String, originUrl: String) {
        val host = runCatching { Uri.parse(originUrl).host?.lowercase() }.getOrNull()
        if (host != "accounts.firefox.com" && host?.endsWith(".firefox.com") != true) {
            return
        }
        val envelope = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val channelId = envelope.optString("id").ifBlank { FXA_CHANNEL_ID }
        val message = envelope.optJSONObject("message") ?: JSONObject()
        val command = message.optString("command")
        val data = message.optJSONObject("data") ?: JSONObject()
        val messageId = message.optString("messageId")

        when (command) {
            CMD_FXA_STATUS -> reply(
                channelId,
                messageId,
                CMD_FXA_STATUS,
                """{"capabilities":{},"signedInUser":null}""",
            )
            CMD_CAN_LINK_ACCOUNT -> reply(
                channelId,
                messageId,
                CMD_CAN_LINK_ACCOUNT,
                """{"ok":true}""",
            )
            CMD_LOGIN, "fxaccounts:oauth_login" -> {
                val token = data.optString("sessionToken", "").trim()
                    .ifBlank { data.optString("token", "").trim() }
                if (SESSION_TOKEN_HEX.matches(token)) {
                    notifySessionToken(token)
                }
                if (messageId.isNotBlank()) {
                    reply(channelId, messageId, command, """{"ok":true}""")
                }
            }
            else -> {
                if (messageId.isNotBlank()) {
                    reply(channelId, messageId, command, """{"ok":true}""")
                }
            }
        }
    }

    private fun notifySessionToken(token: String) {
        if (!SESSION_TOKEN_HEX.matches(token) || token == lastSessionToken) return
        lastSessionToken = token
        runCatching { CookieManager.getInstance().flush() }
        val view = webViewRef.get()
        if (view != null) {
            view.post { onSessionToken(token) }
        } else {
            onSessionToken(token)
        }
    }

    private fun reply(channelId: String, messageId: String, command: String, dataJson: String) {
        val view = webViewRef.get() ?: return
        val script = "window.__foxyReply && window.__foxyReply(" +
            "${jsString(channelId)}, ${jsString(messageId)}, ${jsString(command)}, $dataJson);"
        view.post {
            runCatching { view.evaluateJavascript(script, null) }
                .onFailure { AppLogger.w(TAG, "could not answer webchannel command $command", it) }
        }
    }
}

data class MozillaLoginUiState(
    val browserStartUrl: String? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val signedIn: Boolean = false,
)

/** Drives the Mozilla account sign-in: opens the in-app browser, exchanges the token. */
class MozillaLoginViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as ChumpyApp
    private val repository = app.authRepository
    private val _uiState = MutableStateFlow(MozillaLoginUiState())
    val uiState: StateFlow<MozillaLoginUiState> = _uiState.asStateFlow()
    val storageError: StateFlow<String?> = repository.storageError

    private var operation: Job? = null
    private var generation = 0

    fun startBrowserLogin() {
        if (_uiState.value.isLoading || _uiState.value.browserStartUrl != null) return
        // A fresh state every time: this view model outlives a sign-out, and the
        // previous login's "signedIn" must not seal the gate for the next one.
        _uiState.value = MozillaLoginUiState(browserStartUrl = repository.getBrowserLoginUrl())
    }

    fun cancelVerification() {
        reset()
    }

    /**
     * Clears a finished login. The view model is scoped to the activity, so it outlives
     * the gate: without this a later sign-out would reopen the old browser page instead
     * of the welcome screen.
     */
    fun reset() {
        generation++
        operation?.cancel()
        operation = null
        _uiState.value = MozillaLoginUiState()
    }

    fun completeBrowserLogin(sessionToken: String) {
        if (operation?.isActive == true || _uiState.value.isLoading || _uiState.value.signedIn) return
        if (_uiState.value.browserStartUrl == null) return
        val requestGeneration = ++generation
        _uiState.update { it.copy(isLoading = true, errorMessage = null) }
        operation = viewModelScope.launch {
            try {
                val result = withTimeout(300_000L) { repository.completeBrowserLogin(sessionToken) }
                if (generation != requestGeneration) return@launch
                result
                    .onSuccess {
                        // Keep the browser on screen (the page the user just finished
                        // with) until the shell takes over on the session flip.
                        _uiState.update { it.copy(signedIn = true) }
                    }
                    .onFailure {
                        if (!it.isUnconfirmedSession()) {
                            _uiState.update { s ->
                                s.copy(
                                    errorMessage = it.message
                                        ?: app.getString(R.string.account_sign_in_failed),
                                )
                            }
                        }
                    }
            } catch (_: TimeoutCancellationException) {
                if (generation == requestGeneration)
                    _uiState.update { it.copy(errorMessage = app.getString(R.string.account_sign_in_timeout)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation == requestGeneration)
                    _uiState.update { it.copy(errorMessage = app.getString(R.string.account_sign_in_failed)) }
            } finally {
                if (generation == requestGeneration) _uiState.update { it.copy(isLoading = false) }
            }
        }
    }
}

/**
 * The first-run gate, in Chumpy's home-screen clothes: the app's mark beside the waving
 * hand, and instead of a subscription field the one way in — signing in with a Mozilla
 * account, in a browser inside Chumpy itself. Once the account session lands, the app
 * pulls FoxyVPN's server directory and the main shell takes over.
 */
@Composable
fun WelcomeScreen() {
    val model: MozillaLoginViewModel = viewModel()
    val state by model.uiState.collectAsStateWithLifecycle()
    val storageError by model.storageError.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // Signed in earlier, now back at the gate (the user signed out): the finished login
    // is stale, so the gate opens on its welcome face, not the old browser page.
    val hasSession by (LocalContext.current.applicationContext as ChumpyApp)
        .tokenStore.hasSession.collectAsStateWithLifecycle()
    val staleLogin = state.signedIn && !hasSession
    LaunchedEffect(staleLogin) {
        if (staleLogin) model.reset()
    }

    val browserStartUrl = state.browserStartUrl.takeUnless { staleLogin }
    if (browserStartUrl != null) {
        AccountBrowser(
            startUrl = browserStartUrl,
            busy = state.isLoading,
            errorMessage = state.errorMessage,
            onSessionCaptured = model::completeBrowserLogin,
            onCanceled = model::cancelVerification,
        )
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 24.dp),
        ) {
            Box(Modifier.weight(1f)) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth(),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_chumpy_mark),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(56.dp),
                        )
                        WavingHand(modifier = Modifier.size(56.dp))
                    }
                    Spacer(Modifier.height(24.dp))
                    Text(
                        text = stringResource(R.string.account_sign_in_title),
                        style = MaterialTheme.typography.displayMedium,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.account_sign_in_subtitle),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(24.dp))

            Column(
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    onClick = model::startBrowserLogin,
                    enabled = !state.isLoading,
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Text(
                            text = stringResource(R.string.account_sign_in_button),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.account_sign_in_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                (state.errorMessage ?: storageError)?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Start,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun AccountBrowser(
    startUrl: String,
    busy: Boolean,
    errorMessage: String?,
    onSessionCaptured: (String) -> Unit,
    onCanceled: () -> Unit,
) {
    var webViewInstance by remember { mutableStateOf<WebView?>(null) }
    var pageTitle by remember { mutableStateOf("") }
    var pageProgress by remember { mutableIntStateOf(0) }
    var pageLoaded by remember { mutableStateOf(false) }
    val currentOnSession by rememberUpdatedState(onSessionCaptured)
    val currentOnCanceled by rememberUpdatedState(onCanceled)

    BackHandler(enabled = true) {
        if (webViewInstance?.canGoBack() == true) webViewInstance?.goBack() else currentOnCanceled()
    }

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
        ) {
            IconButton(
                onClick = {
                    if (webViewInstance?.canGoBack() == true) webViewInstance?.goBack() else currentOnCanceled()
                },
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_arrow_back),
                    contentDescription = null,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    pageTitle.ifBlank { stringResource(R.string.account_sign_in_browser_title) },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                )
                Text(
                    stringResource(R.string.account_sign_in_browser_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else if (!pageLoaded || pageProgress < 100) {
            LinearProgressIndicator(
                progress = { pageProgress / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (errorMessage != null) {
            Text(
                text = errorMessage,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        Box(Modifier.weight(1f)) {
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        webViewInstance = this
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadWithOverviewMode = true
                        settings.useWideViewPort = true
                        settings.userAgentString = FirefoxAccountHeaders.browserUserAgent
                        val cookieManager = CookieManager.getInstance()
                        cookieManager.setAcceptCookie(true)
                        cookieManager.setAcceptThirdPartyCookies(this, true)
                        val bridge = WebChannelBridge(this) { token -> currentOnSession(token) }
                        addJavascriptInterface(bridge, "foxyWebChannel")
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest,
                            ): Boolean {
                                val scheme = request.url.scheme?.lowercase().orEmpty()
                                if (scheme != "http" && scheme != "https") return false
                                val host = request.url.host?.lowercase().orEmpty()
                                if (host == "accounts.firefox.com" ||
                                    host.endsWith(".firefox.com") ||
                                    host == "mozilla.org" ||
                                    host.endsWith(".mozilla.org")
                                ) {
                                    return false
                                }
                                runCatching {
                                    val intent = Intent(Intent.ACTION_VIEW, request.url).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    view.context.startActivity(intent)
                                }
                                return true
                            }

                            override fun onPageStarted(
                                view: WebView,
                                url: String?,
                                favicon: android.graphics.Bitmap?,
                            ) {
                                super.onPageStarted(view, url, favicon)
                                pageLoaded = false
                                runCatching { view.evaluateJavascript(WEBCHANNEL_HOOK_JS, null) }
                            }

                            override fun onPageFinished(view: WebView, url: String?) {
                                super.onPageFinished(view, url)
                                pageLoaded = true
                                pageTitle = view.title.orEmpty()
                                runCatching { CookieManager.getInstance().flush() }
                                runCatching { view.evaluateJavascript(WEBCHANNEL_HOOK_JS, null) }
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                pageProgress = newProgress
                            }

                            override fun onConsoleMessage(message: android.webkit.ConsoleMessage?): Boolean {
                                message?.message()?.let { AppLogger.d(TAG, "console: $it") }
                                return super.onConsoleMessage(message)
                            }
                        }
                        loadUrl(startUrl)
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { view ->
                    webViewInstance = null
                    view.stopLoading()
                    view.destroy()
                },
            )
        }
    }
}

/** The wavy hand from Google Fonts, waving the way the emoji did: a couple of swings
 *  pivoting at the wrist, then a rest, forever. */
@Composable
private fun WavingHand(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "wave")
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 2400
                0f at 0
                16f at 160
                -8f at 320
                16f at 480
                -4f at 640
                10f at 800
                0f at 1000 using LinearEasing
                0f at 2400
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "wave rotation",
    )
    Icon(
        painter = painterResource(R.drawable.ic_waving_hand),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = modifier.graphicsLayer {
            rotationZ = rotation
            transformOrigin = TransformOrigin(0.22f, 0.78f)
        },
    )
}
