package ma.habous.mosquetv

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var audioManager: AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var prayerLockActive = false
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastBackPressTime = 0L
    private var adhanBytes: ByteArray? = null

    private val appUrl = "https://appassets.androidplatform.net/assets/web/index.html"
    private val FILE_CHOOSER_REQUEST_CODE = 1001

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        wakeAndKeepTvScreenOn()
        hideSystemUI()
        scheduleDefaultAssetsAlarms()

        adhanBytes = try {
            assets.open("web/adhan.mp3").use { it.readBytes() }
        } catch (_: Exception) {
            null
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = true
            allowContentAccess = true
        }

        webView.addJavascriptInterface(AndroidTvBridge(), "AndroidTvBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return super.shouldInterceptRequest(view, request)
                if (uri.toString().contains("adhan.mp3", ignoreCase = true)) {
                    return serveAdhanWithRangeSupport(request)
                }
                return assetLoader.shouldInterceptRequest(uri)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST_CODE)
                    true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }
        }

        val launchedForAdhan = intent?.getBooleanExtra("TRIGGER_ADHAN", false) == true
        val startUrl = if (launchedForAdhan) "$appUrl?adhanTrigger=1" else appUrl
        if (launchedForAdhan) {
            pauseOtherTvMediaApps()
            prayerLockActive = true
        }
        webView.loadUrl(startUrl)
        webView.requestFocus()
    }

    private fun serveAdhanWithRangeSupport(request: WebResourceRequest): WebResourceResponse? {
        val bytes = adhanBytes
        if (bytes == null || bytes.isEmpty()) {
            runOnUiThread {
                Toast.makeText(this, "ملف adhan.mp3 غير موجود داخل assets/web", Toast.LENGTH_LONG).show()
            }
            return null
        }

        val total = bytes.size
        val rangeHeader = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Range", ignoreCase = true) }
            ?.value

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val parts = rangeHeader.removePrefix("bytes=").split("-")
            val start = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, total - 1) ?: 0
            val end = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(start, total - 1) ?: (total - 1)
            val len = end - start + 1
            val headers = mapOf(
                "Accept-Ranges" to "bytes",
                "Content-Range" to "bytes $start-$end/$total",
                "Content-Length" to len.toString(),
                "Access-Control-Allow-Origin" to "*"
            )
            return WebResourceResponse(
                "audio/mpeg",
                null,
                206,
                "Partial Content",
                headers,
                ByteArrayInputStream(bytes, start, len)
            )
        }

        val headers = mapOf(
            "Accept-Ranges" to "bytes",
            "Content-Length" to total.toString(),
            "Access-Control-Allow-Origin" to "*"
        )
        return WebResourceResponse(
            "audio/mpeg",
            null,
            200,
            "OK",
            headers,
            ByteArrayInputStream(bytes)
        )
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == FILE_CHOOSER_REQUEST_CODE) {
            val results = if (resultCode == Activity.RESULT_OK && data?.data != null) {
                arrayOf(data.data!!)
            } else {
                null
            }
            filePathCallback?.onReceiveValue(results)
            filePathCallback = null
        }
    }

    private fun scheduleDefaultAssetsAlarms() {
        try {
            val prefs = getSharedPreferences("morocco_adhan_prefs", Context.MODE_PRIVATE)
            val savedJson = prefs.getString("last_schedule_json", null)
            val jsonToUse = savedJson ?: assets.open("tv-adhan-schedule.json").bufferedReader().use { it.readText() }
            AdhanAlarmReceiver.scheduleAllFromJson(applicationContext, jsonToUse)
        } catch (_: Exception) {
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("TRIGGER_ADHAN", false)) {
            wakeAndKeepTvScreenOn()
            pauseOtherTvMediaApps()
            prayerLockActive = true
            webView.evaluateJavascript("window.dispatchEvent(new CustomEvent('android-tv-adhan-trigger'))", null)
        }
    }

    private fun wakeAndKeepTvScreenOn() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        )
    }

    private fun pauseOtherTvMediaApps() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(true)
                .build()
            focusRequest?.let { audioManager.requestAudioFocus(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null,
                AudioManager.STREAM_ALARM,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            )
        }

        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
    }

    private fun releaseTvToPreviousApp() {
        prayerLockActive = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
        runOnUiThread {
            moveTaskToBack(true)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemUI()
            webView.requestFocus()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (prayerLockActive && (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME)) {
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val now = System.currentTimeMillis()
            if (now - lastBackPressTime < 600) {
                webView.evaluateJavascript("window.dispatchEvent(new KeyboardEvent('keydown', { key: 's', bubbles: true }))", null)
                lastBackPressTime = 0L
            } else {
                webView.evaluateJavascript("window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))", null)
                lastBackPressTime = now
            }
            return true
        }
        val mappedJsKey = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
            KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
            KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "Enter"
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> "s"
            else -> null
        }
        if (mappedJsKey != null) {
            webView.evaluateJavascript(
                "window.dispatchEvent(new KeyboardEvent('keydown', { key: '$mappedJsKey', bubbles: true }))",
                null
            )
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }

    inner class AndroidTvBridge {
        @JavascriptInterface
        fun scheduleDailyAdhanAlarms(scheduleJson: String) {
            val prefs = getSharedPreferences("morocco_adhan_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("last_schedule_json", scheduleJson).apply()
            AdhanAlarmReceiver.scheduleAllFromJson(applicationContext, scheduleJson)
        }

        @JavascriptInterface
        fun pauseOtherTvMedia() {
            pauseOtherTvMediaApps()
        }

        @JavascriptInterface
        fun setPrayerLockActive(locked: Boolean) {
            prayerLockActive = locked
        }

        @JavascriptInterface
        fun releaseTvToPreviousApp() {
            this@MainActivity.releaseTvToPreviousApp()
        }
    }
}
