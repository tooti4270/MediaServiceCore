package com.liskovsoft.youtubeapi.app.potokennp2.generators

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonWriter
import com.liskovsoft.sharedutils.mylogger.Log
import com.liskovsoft.sharedutils.okhttp.OkHttpManager
import com.liskovsoft.youtubeapi.app.potokennp2.core.BadWebViewException
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenException
import com.liskovsoft.youtubeapi.app.potokennp2.core.PoTokenGenerator
import com.liskovsoft.youtubeapi.app.potokennp2.core.awaitOrThrow
import com.liskovsoft.youtubeapi.app.potokennp2.core.buildExceptionForJsError
import com.liskovsoft.youtubeapi.app.potokennp2.misc.HttpCodeException
import com.liskovsoft.youtubeapi.app.potokennp2.misc.PageAnswer
import com.liskovsoft.youtubeapi.app.potokennp2.misc.attemptHomepageChallenge
import com.liskovsoft.youtubeapi.app.potokennp2.misc.evaluateJavascriptLegacy
import com.liskovsoft.youtubeapi.app.potokennp2.misc.hasThermalServiceBug
import com.liskovsoft.youtubeapi.app.potokennp2.misc.hasUsbServiceBug
import com.liskovsoft.youtubeapi.app.potokennp2.misc.parseDescrambledChallengeData
import com.liskovsoft.youtubeapi.app.potokennp2.misc.parseIntegrityTokenData
import com.liskovsoft.youtubeapi.app.potokennp2.misc.potLibPrefix
import com.liskovsoft.youtubeapi.app.potokennp2.misc.stringToU8
import com.liskovsoft.youtubeapi.app.potokennp2.misc.u8ToBase64
import com.liskovsoft.youtubeapi.common.helpers.AppClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * V2 version of https://github.com/Brainicism/bgutil-ytdlp-pot-provider generator with my changes that fix request hanging.
 *
 * The changes compared to V1: https://github.com/Brainicism/bgutil-ytdlp-pot-provider/pull/243/changes
 *
 * NEWTUBE(live-pot-phase1): ported from upstream MediaServiceCore 04c8dff1, where this generator
 * backs the living room (TV) PO token: the BotGuard request key and challenge come from
 * tv_config, not from the web session. The fork had no TV generator at all. Local adaptations,
 * mirroring the ones PoTokenWebView4 already carries (marked NEWTUBE(pot-wv4) there):
 * - compile: OkHttp 4 accessors and doGetRequest/doPostRequest in place of the 4-argument
 *   OkHttpManager.doRequest our SharedModules fork does not have; no RxJava import;
 * - the fork's PoTokenGenerator interface (isExpired(), no expirationMs property);
 * - a mint that does not answer fails with a PoTokenException instead of returning an
 *   unassigned `lateinit`, and a mint error releases its waiter at once;
 * - the homepage challenge goes through the shared, unit-tested attemptHomepageChallenge,
 *   which never throws; /att/get and GenerateIT failures are PoTokenExceptions;
 * - the factory checks the init timeout before reading the half-built generator and closes
 *   a timed-out one;
 * - tokens and BotGuard answers are logged by length only.
 */
internal class TvPoTokenWebView4 private constructor(
    context: Context,
    private val requestKey: String,
    private val presetChallenge: String?,
    private val attClient: AppClient?,
    private var onInitDone: () -> Unit
) : PoTokenGenerator {
    private val webView = WebView(context)
    // A null result means "failed, read initError" (see onInitializationErrorCloseAndCancel)
    private val poTokenEmitters = mutableListOf<Pair<String, (String?) -> Unit>>()
    private var expirationMs: Long = -1
    @Volatile
    var initError: Throwable? = null
    @Volatile
    private var closed = false

    //region Initialization
    init {
        val webViewSettings = webView.settings
        //noinspection SetJavaScriptEnabled we want to use JavaScript!
        webViewSettings.javaScriptEnabled = true
        // MOD: fix AbstractMethodError (Android 8/9)
        setSafeBrowsingEnabled(webViewSettings, false)

        webViewSettings.userAgentString = USER_AGENT
        webViewSettings.blockNetworkLoads = true // the WebView does not need internet access

        // so that we can run async functions and get back the result
        webView.addJavascriptInterface(this, JS_INTERFACE)

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (m.message().contains("Uncaught")) {
                    // There should not be any uncaught errors while executing the code, because
                    // everything that can fail is guarded by try-catch. Therefore, this likely
                    // indicates that there was a syntax error in the code, i.e. the WebView only
                    // supports a really old version of JS.

                    val message = m.message()
                        .removePrefix("Uncaught (in promise) ")
                    val fmt = "\"$message\", source: ${m.sourceId()} (${m.lineNumber()})"
                    Log.e(TAG, "This WebView implementation is broken: $fmt")

                    // Next line cause crashes
                    onInitializationErrorCloseAndCancel(BadWebViewException(fmt))
                }
                return super.onConsoleMessage(m)
            }
        }
    }

    private fun setSafeBrowsingEnabled(settings: WebSettings, enabled: Boolean) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            try {
                WebSettingsCompat.setSafeBrowsingEnabled(settings, enabled)
            } catch (e: AbstractMethodError) { // Sometimes happens on Android 8/9
                e.printStackTrace()
                //getAdapter(settings).setSafeBrowsingEnabled(enabled); // try alt approach from WebSettingsCompat
            }
        }
    }

    /**
     * Must be called right after instantiating [TvPoTokenWebView4] to perform the actual
     * initialization. This will asynchronously go through all the steps needed to load BotGuard,
     * run it, and obtain an `integrityToken`.
     */
    private fun loadHtmlAndObtainBotguard(context: Context) {
        Log.d(TAG, "loadHtmlAndObtainBotguard() called")

        val html = context.assets.open("${potLibPrefix}po_token2.html").bufferedReader()
            .use { it.readText() }

        webView.loadDataWithBaseURL(
            "https://www.youtube.com",
            html.replaceFirst(
                "</script>",
                // calls downloadAndRunBotguard() when the page has finished loading
                "\n$JS_INTERFACE.downloadAndRunBotguard()</script>"
            ),
            "text/html",
            "utf-8",
            null,
        )
    }

    /**
     * Called during initialization by the JavaScript snippet appended to the HTML page content in
     * [loadHtmlAndObtainBotguard] after the WebView content has been loaded.
     */
    @JavascriptInterface
    fun downloadAndRunBotguard() {
        Log.d(TAG, "downloadAndRunBotguard() called")

        // PATCH(unstem 2026-08): always mint from the homepage's
        // (ytcfg, ytAtN) pair — plugin-passed challenges lack their
        // page's ytcfg/EVENT_ID and /att/get tokens are rejected.
        // BotGuard reads yt.config_.EVENT_ID
        // NOTE: with ytcfg pot becomes smaller: 120 chars instead of regular 124
        // NOTE: if there is no preset challenge but the client is given, the program is taken from /att/get for that client
        // NEWTUBE(live-pot-phase1): nothing here throws out of the @JavascriptInterface method;
        // a failed challenge chain fails the build instead (PoTokenWebView4's rule (c)).
        val (parsedChallengeData, ytcfg) = try {
            presetChallenge?.let { Pair(parseDescrambledChallengeData(it), null) }
                ?: attClient?.let { getLegacyChallengeData(it) }
                ?: getChallengeFromHomepage() ?: getLegacyChallengeData(AppClient.WEB)
        } catch (e: Throwable) {
            onInitializationErrorCloseAndCancel(asInitError(e))
            return
        }

        // The page config goes into the script once (PoTokenWebView4 does the same).
        val ytInit = if (ytcfg != null) "yt = { config_: $ytcfg }" else ""

        runOnMainThread {
            if (closed) return@runOnMainThread
            webView.evaluateJavascriptLegacy(
                """try {
                    $ytInit
                    runBotGuard($parsedChallengeData).then(function (result) {
                        webPoSignalOutput = result.webPoSignalOutput
                        if (!webPoSignalOutput.length)
                            $JS_INTERFACE.onJsInitializationError("webPoSignalOutput is empty")
                        else
                            $JS_INTERFACE.onRunBotguardResult(result.botguardResponse)
                    }, function (error) {
                        $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                    })
                } catch (error) {
                    $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                }""",
                null
            )
        }
    }

    /**
     * The homepage's (ytcfg, ytAtN) pair, through the shared attemptHomepageChallenge: it never
     * throws, so any failure here moves on to /att/get, as bgutil's try/catch does.
     */
    private fun getChallengeFromHomepage(): Pair<String, String?>? {
        val attempt = attemptHomepageChallenge(
            fetchPage = { fetch(HOMEPAGE_URL, null, HOMEPAGE_HEADERS) },
            descramble = { parseDescrambledChallengeData(it) }
        )

        val parsedChallengeData = attempt.challengeData

        if (parsedChallengeData == null) {
            Log.w(TAG, "homepage-challenge: ${attempt.info.homepageFailure}, falling back to /att/get")
            return null
        }

        if (attempt.ytcfg == null) {
            Log.w(TAG, "homepage-challenge: no ytcfg found (EVENT_ID missing)")
        }

        Log.d(TAG, "Using challenge from the homepage (patched)")

        return Pair(parsedChallengeData, attempt.ytcfg)
    }

    /**
     * Using challenge from /att/get (legacy fallback). Failures throw; see [downloadAndRunBotguard].
     */
    private fun getLegacyChallengeData(client: AppClient): Pair<String, String?> {
        val body = JsonWriter.string(
            JsonObject.builder()
                .`object`("context")
                    .`object`("client")
                        .value("clientName", client.clientName)
                        .value("clientVersion", client.clientVersion)
                    .end()
                .end()
                .value("engagementType", "ENGAGEMENT_TYPE_UNBOUND")
                .done()
        )

        val responseBody = fetch(
            "https://www.youtube.com/youtubei/v1/att/get?prettyPrint=false",
            body,
            BOTGUARD_HEADERS + ("Content-Type" to "application/json")
        ).body

        Log.d(TAG, "Using challenge from /att/get (legacy fallback)")

        return Pair(parseDescrambledChallengeData(responseBody), null)
    }

    /**
     * Called during initialization by the JavaScript snippets from either
     * [downloadAndRunBotguard] or [onRunBotguardResult].
     */
    @JavascriptInterface
    fun onJsInitializationError(error: String) {
        Log.e(TAG, error)
        onInitializationErrorCloseAndCancel(buildExceptionForJsError(error))
    }

    /**
     * Called during initialization by the JavaScript snippet from [downloadAndRunBotguard] after
     * obtaining the BotGuard execution output [botguardResponse].
     */
    @JavascriptInterface
    fun onRunBotguardResult(botguardResponse: String) {
        Log.d(TAG, "botguardResponse: ${botguardResponse.length} chars")

        // NOTE: both urls can be used to get botguard response.
        // The first on produces more reliable token (without 403 error) but may hang upon request.
        // "$BASE_URL/\$rpc/google.internal.waa.v1.Waa/GenerateIT"
        // "https://www.youtube.com/api/jnn/v1/GenerateIT"
        val (integrityToken, expirationTimeInSeconds) = try {
            val responseBody = fetch(
                "https://www.youtube.com/api/jnn/v1/GenerateIT",
                "[ \"${requestKey}\", \"$botguardResponse\" ]",
                BOTGUARD_HEADERS
            ).body

            Log.d(TAG, "GenerateIT response: ${responseBody.length} chars")
            parseIntegrityTokenData(responseBody)
        } catch (e: Exception) {
            onInitializationErrorCloseAndCancel(asInitError(e))
            return
        }

        // MOD: backport Instant.now().plusSeconds
        // leave 10 minutes of margin just to be sure
        expirationMs = System.currentTimeMillis() + ((expirationTimeInSeconds - 600) * 1_000)

        runOnMainThread {
            if (closed) return@runOnMainThread
            webView.evaluateJavascriptLegacy(
                """try {
                        getMinter = webPoSignalOutput[0]
                        mintCallback = getMinter($integrityToken)
                        if (typeof mintCallback === 'undefined')
                            $JS_INTERFACE.onJsInitializationError("mintCallback is not defined")
                        else
                            ${JS_INTERFACE}.onJsInitializationDone($expirationTimeInSeconds)
                        webPoSignalOutput = null
                        getMinter = null
                    } catch (error) {
                        ${JS_INTERFACE}.onJsInitializationError(error + "\n" + error.stack)
                    }""",
                null
            )
        }
    }

    @JavascriptInterface
    fun onJsInitializationDone(expirationTimeInSeconds: Long) {
        Log.d(TAG, "initialization finished, expiration=${expirationTimeInSeconds}s")
        onInitDone()
    }
    //endregion

    //region Obtaining poTokens
    override fun generatePoToken(identifier: String): String {
        Log.d(TAG, "generatePoToken() called")

        if (closed) {
            throw initError ?: PoTokenException("$TAG: generator is closed")
        }

        val latch = CountDownLatch(1)
        var pot: String? = null

        addPoTokenEmitter(identifier) {
            pot = it
            latch.countDown()
        }

        val u8Identifier = stringToU8(identifier)

        runOnMainThread {
            if (closed) return@runOnMainThread
            webView.evaluateJavascriptLegacy(
                """try {
                        poTokenU8 = obtainPoToken($u8Identifier)
                        poTokenU8String = ""
                        for (i = 0; i < poTokenU8.length; i++) {
                            if (i != 0) poTokenU8String += ","
                            poTokenU8String += poTokenU8[i]
                        }
                        $JS_INTERFACE.onObtainPoTokenResult("$identifier", poTokenU8String)
                        poTokenU8 = null
                        poTokenU8String = null
                    } catch (error) {
                        $JS_INTERFACE.onObtainPoTokenError("$identifier", error + "\n" + error.stack)
                    }""",
                null
            )
        }

        awaitOrThrow(latch, MINT_TIMEOUT_MS, "$TAG mint")

        initError?.let { throw it }

        return pot ?: throw PoTokenException("$TAG: mint finished without a token")
    }

    override fun isExpired(): Boolean {
        return System.currentTimeMillis() > expirationMs
    }

    /**
     * Called by the JavaScript snippet from [generatePoToken] when an error occurs in calling the
     * JavaScript `obtainPoToken()` function.
     */
    @JavascriptInterface
    fun onObtainPoTokenError(identifier: String, error: String) {
        val msg = "onObtainPoTokenError: identifier=$identifier error=$error"
        Log.e(TAG, msg)
        onInitializationErrorCloseAndCancel(buildExceptionForJsError(msg))
    }

    /**
     * Called by the JavaScript snippet from [generatePoToken] with the original identifier and
     * the result of the JavaScript `obtainPoToken()` function.
     */
    @JavascriptInterface
    fun onObtainPoTokenResult(identifier: String, poTokenU8: String) {
        val poToken = u8ToBase64(poTokenU8)

        Log.d(TAG, "Generated poToken: identifier=$identifier, ${poToken.length} chars")
        popPoTokenEmitter(identifier)?.invoke(poToken)
    }

    //endregion

    //region Handling multiple emitters
    /**
     * Adds the ([identifier], [emitter]) pair to the [poTokenEmitters] list. This makes it so that
     * multiple poToken requests can be generated in parallel, and the results will be notified to
     * the right emitters.
     */
    private fun addPoTokenEmitter(identifier: String, emitter: (String?) -> Unit) {
        synchronized(poTokenEmitters) {
            poTokenEmitters.add(Pair(identifier, emitter))
        }
    }

    /**
     * Extracts and removes from the [poTokenEmitters] list an emitter based on its
     * [identifier]. The emitter is supposed to be used immediately after to either signal a success
     * or an error.
     */
    private fun popPoTokenEmitter(identifier: String): ((String?) -> Unit)? {
        return synchronized(poTokenEmitters) {
            poTokenEmitters.indexOfFirst { it.first == identifier }.takeIf { it >= 0 }?.let {
                poTokenEmitters.removeAt(it).second
            }
        }
    }

    /**
     * Clears [poTokenEmitters] and returns its previous contents. The emitters are supposed to be
     * used immediately after to either signal a success or an error.
     */
    private fun popAllPoTokenEmitters(): List<Pair<String, (String?) -> Unit>> {
        return synchronized(poTokenEmitters) {
            val result = poTokenEmitters.toList()
            poTokenEmitters.clear()
            result
        }
    }
    //endregion

    //region Utils
    /**
     * NEWTUBE(live-pot-phase1): PoTokenWebView4's fetch, shared shape: every non-200 or empty
     * answer throws, and each caller decides what that means. Upstream's
     * makeBotguardServiceRequest closed the generator on an error but still returned the error
     * body to be parsed.
     */
    private fun fetch(url: String, data: String?, headers: Map<String, String>): PageAnswer {
        val manager = OkHttpManager.instance()
        val response = if (data == null)
            manager.doGetRequest(url, headers)
        else
            manager.doPostRequest(url, headers, data, null)

        return response.use {
            val httpCode = it.code

            if (httpCode != 200) {
                throw HttpCodeException(httpCode)
            }

            val body = it.body?.string()
                ?: throw PoTokenException("Response body is empty. Response code: $httpCode")

            PageAnswer(body, it.request.url.host)
        }
    }

    /**
     * Handles any error happening during initialization, releasing resources and sending the error
     * to the waiting mints (they read [initError]).
     */
    private fun onInitializationErrorCloseAndCancel(error: Throwable) {
        initError = error
        popAllPoTokenEmitters().forEach { it.second(null) }
        runOnMainThread {
            try {
                close()
            } catch (e: Exception) {
                Log.e(TAG, "close() failed: ${e.javaClass.simpleName}")
            } finally {
                // throw error
                onInitDone()
            }
        }
    }

    /**
     * Releases all [webView] resources.
     */
    @MainThread
    override fun close() {
        if (closed) return
        closed = true

        webView.clearHistory()
        // clears RAM cache and disk cache (globally for all WebViews)
        webView.clearCache(true)

        // ensures that the WebView isn't doing anything when destroying it
        webView.loadUrl("about:blank")

        webView.onPause()
        webView.removeAllViews()
        webView.destroy()
    }
    //endregion

    companion object : PoTokenGenerator.Factory {
        private val TAG = TvPoTokenWebView4::class.simpleName
        // Public API key used by BotGuard, which has been got by looking at BotGuard requests
        private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw" // NOSONAR
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private const val USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36(KHTML, like Gecko)"
        //private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
        //    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"
        private const val JS_INTERFACE = "PoTokenWebView"
        private const val BASE_URL = "https://jnn-pa.googleapis.com"
        private const val HOMEPAGE_URL = "https://www.youtube.com"
        private const val INIT_TIMEOUT_MS = 20_000L
        private const val MINT_TIMEOUT_MS = 10_000L

        // The BotGuard/InnerTube endpoints (GenerateIT, /att/get): upstream's defaults.
        private val BOTGUARD_HEADERS = mapOf(
            // replace the downloader user agent
            "User-Agent" to USER_AGENT,
            "Accept" to "application/json",
            "Content-Type" to "application/json+protobuf",
            "x-goog-api-key" to GOOGLE_API_KEY,
            "x-user-agent" to "grpc-web-javascript/0.1",
        )

        // The homepage GET as a browser page load, with yt-dlp's consent cookie (PoTokenWebView4 (d)).
        private val HOMEPAGE_HEADERS = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.7",
            "Cookie" to "SOCS=CAI",
        )

        override fun newPoTokenGenerator(context: Context): PoTokenGenerator = newPoTokenGenerator(context, REQUEST_KEY, null)

        /**
         * @param requestKey BotGuard request key (web and TV clients have different ones)
         * @param presetChallenge ready to use challenge JSON (with `bgChallenge`). Null - fetch the web one.
         * @param attClient used only when [presetChallenge] is null: fetch the challenge (program) from /att/get for this client
         */
        fun newPoTokenGenerator(
            context: Context, requestKey: String, presetChallenge: String?, attClient: AppClient? = null
        ): PoTokenGenerator {
            if (hasThermalServiceBug(context)) {
                throw BadWebViewException("ThermalService isn't available")
            }

            if (hasUsbServiceBug(context)) {
                throw BadWebViewException("Usb service isn't available")
            }

            val latch = CountDownLatch(1)

            // A nullable holder instead of upstream's lateinit, as in PoTokenWebView4.
            val potWvRef = AtomicReference<TvPoTokenWebView4?>()
            var initError: Throwable? = null

            runOnMainThread {
                val potWv = try {
                    TvPoTokenWebView4(context, requestKey, presetChallenge, attClient) { latch.countDown() }
                } catch (e: Throwable) {
                    initError = BadWebViewException("${e::class.simpleName}: ${e.message}")
                    latch.countDown()
                    return@runOnMainThread
                }
                potWvRef.set(potWv)
                try {
                    potWv.loadHtmlAndObtainBotguard(context)
                } catch (e: Exception) {
                    potWv.onInitializationErrorCloseAndCancel(
                        BadWebViewException("${e::class.simpleName}: ${e.message}"))
                }
            }

            val completed = latch.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)

            initError?.let { throw it }

            val potWv = potWvRef.get()

            // The timeout is checked before the half-built generator is read, and a timed-out
            // generator is closed (PoTokenWebView4's fix (a)).
            if (!completed || potWv == null) {
                runOnMainThread {
                    try {
                        potWvRef.get()?.close()
                    } catch (e: Exception) {
                        Log.e(TAG, "close() failed: ${e.javaClass.simpleName}")
                    }
                }
                throw PoTokenException("$TAG: failed to initialize within ${INIT_TIMEOUT_MS / 1_000} s")
            }

            potWv.initError?.let { throw it }

            return potWv
        }

        /**
         * NEWTUBE(live-pot-phase1): the error an init step failed with, as the provider expects
         * it: a PoTokenException or a BadWebViewException, never a raw network exception.
         */
        private fun asInitError(e: Throwable): Throwable =
            if (e is PoTokenException || e is BadWebViewException) e
            else PoTokenException("${e.javaClass.simpleName}: ${e.message}")

        /**
         * Runs [runnable] on the main thread using `Handler(Looper.getMainLooper()).post()`.
         */
        private fun runOnMainThread(
            runnable: Runnable
        ) {
            if (!Handler(Looper.getMainLooper()).post(runnable)) {
                throw PoTokenException("Could not run on main thread")
            }
        }
    }
}
