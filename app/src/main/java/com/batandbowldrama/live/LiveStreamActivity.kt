package com.batandbowldrama.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.gl.render.filters.ViewFilterRender
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.library.rtmp.RtmpCamera2
import com.pedro.library.view.OpenGlView

class LiveStreamActivity : AppCompatActivity(), ConnectChecker, SurfaceHolder.Callback {

    private lateinit var openGlView: OpenGlView
    private lateinit var overlayWebView: WebView
    private lateinit var rtmpCamera2: RtmpCamera2
    private lateinit var statusText: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var viewFilterRender: ViewFilterRender? = null
    private var activeStreamKey: String = ""
    private var streamDestinationUrl: String = ""
    private var selectedDesign: String = "classic"
    private var overlayUrl: String = ""
    private var isSurfaceReady = false
    private var triedPlainRtmpFallback = false

    private val overlaySyncRunnable = object : Runnable {
        override fun run() {
            if (::rtmpCamera2.isInitialized && rtmpCamera2.isStreaming) {
                refreshOverlayGlFilter()
            }
            mainHandler.postDelayed(this, 1500L)
        }
    }

    companion object {
        private const val REQ_PERMISSIONS = 101
        private const val PREFS_NAME = "bbd_live_prefs"
        private const val KEY_SAVED_STREAM = "saved_stream_key"
        private const val KEY_SELECTED_DESIGN = "selected_overlay_design"
        private const val DEFAULT_FALLBACK_KEY = "8r32-m172-hxcs-tu6x-44cu"
        private const val YOUTUBE_RTMPS_BASE = "rtmps://a.rtmp.youtube.com/live2/"
        private const val YOUTUBE_RTMP_BASE = "rtmp://a.rtmp.youtube.com/live2/"
    }

    inner class OverlayBridge {
        @JavascriptInterface
        fun setSelectedDesign(designName: String) {
            val normalized = normalizeDesign(designName)
            if (normalized.isNotEmpty()) {
                selectedDesign = normalized
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SELECTED_DESIGN, selectedDesign)
                    .apply()
                runOnUiThread {
                    applySelectedOverlayDesign(overlayWebView, selectedDesign)
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val rawIncoming = intent.getStringExtra("RTMPS_URL")
            ?: intent.getStringExtra("STREAM_KEY")
            ?: intent.getStringExtra("streamKey")
            ?: intent.getStringExtra("rtmpsUrl")
            ?: intent.getStringExtra("key")
            ?: ""

        if (rawIncoming.isNotBlank()) {
            prefs.edit().putString(KEY_SAVED_STREAM, rawIncoming.trim()).apply()
        }

        activeStreamKey = rawIncoming.trim().ifEmpty {
            prefs.getString(KEY_SAVED_STREAM, DEFAULT_FALLBACK_KEY).orEmpty()
        }
        streamDestinationUrl = buildYouTubeStreamUrl(activeStreamKey, useRtmps = false)

        val passedOverlayUrl = intent.getStringExtra("OVERLAY_URL")
            ?: "https://billowing-sun-eabf.batandbowldrama.workers.dev/?overlay=1&match=BBDLIVE"

        val intentDesign = intent.getStringExtra("OVERLAY_DESIGN")
            ?: intent.getStringExtra("overlayDesign")
            ?: intent.getStringExtra("design")
            ?: Regex("[?&](?:design|theme|style)=([^&]+)", RegexOption.IGNORE_CASE)
                .find(passedOverlayUrl)?.groupValues?.get(1)
            ?: ""

        selectedDesign = if (intentDesign.isNotBlank()) {
            val norm = normalizeDesign(intentDesign)
            prefs.edit().putString(KEY_SELECTED_DESIGN, norm).apply()
            norm
        } else {
            prefs.getString(KEY_SELECTED_DESIGN, "classic") ?: "classic"
        }

        overlayUrl = buildOverlayUrlWithDesign(passedOverlayUrl, selectedDesign)

        val rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. Bottom Layer: OpenGlView for live Camera2 preview & GL compositing
        openGlView = OpenGlView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout.addView(openGlView)

        // 2. Middle Layer: Transparent WebView captured by ViewFilterRender into the RTMP stream
        overlayWebView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(OverlayBridge(), "BBDLiveBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    applySelectedOverlayDesign(view, selectedDesign)
                    refreshOverlayGlFilter()
                }
            }
            loadUrl(overlayUrl)
        }
        rootLayout.addView(overlayWebView)

        // 3. Top Layer: Live status & camera controls (outside the GL filter so controls aren't broadcast)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 24, 28, 16)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(topBar) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(24 + insets.left, 20 + insets.top, 28 + insets.right, 16)
            windowInsets
        }

        statusText = TextView(this).apply {
            text = "● READY"
            setTextColor(Color.parseColor("#FF5252"))
            textSize = 14f
            setPadding(0, 0, 24, 0)
        }

        val flipBtn = Button(this).apply {
            text = "FLIP"
            setBackgroundColor(Color.parseColor("#424242"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                try {
                    rtmpCamera2.switchCamera()
                } catch (e: Exception) {
                    Toast.makeText(
                        this@LiveStreamActivity,
                        "Switch failed: ${e.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        val endBtn = Button(this).apply {
            text = "END LIVE"
            setBackgroundColor(Color.parseColor("#D32F2F"))
            setTextColor(Color.WHITE)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 16 }
            layoutParams = lp
            setOnClickListener { stopAndClose() }
        }

        topBar.addView(statusText)
        topBar.addView(flipBtn)
        topBar.addView(endBtn)
        rootLayout.addView(topBar)

        setContentView(rootLayout)

        rtmpCamera2 = RtmpCamera2(openGlView, this)
        openGlView.holder.addCallback(this)

        if (!hasPermissions()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                REQ_PERMISSIONS
            )
        }
    }

    private fun attachOverlayFilterToGl() {
        try {
            val filter = viewFilterRender ?: ViewFilterRender().also { viewFilterRender = it }
            filter.setView(overlayWebView)
            rtmpCamera2.glInterface.setFilter(filter)
        } catch (_: Exception) {
        }
    }

    private fun refreshOverlayGlFilter() {
        try {
            viewFilterRender?.setView(overlayWebView)
            overlayWebView.invalidate()
        } catch (_: Exception) {
        }
    }

    private fun normalizeDesign(raw: String): String {
        val cleaned = raw.trim().lowercase()
        return when {
            cleaned.contains("design 1") || cleaned == "design1" || cleaned == "1" || cleaned.contains("cyber") -> "design1"
            cleaned.contains("design 2") || cleaned == "design2" || cleaned == "2" || cleaned.contains("glass") -> "design2"
            cleaned.contains("design 3") || cleaned == "design3" || cleaned == "3" || cleaned.contains("future") -> "design3"
            else -> "classic"
        }
    }

    private fun buildOverlayUrlWithDesign(baseUrl: String, design: String): String {
        val withoutDesign = baseUrl
            .replace(Regex("([?&])(?:design|theme|style)=[^&]*", RegexOption.IGNORE_CASE), "$1")
            .replace("?&", "?")
            .replace("&&", "&")
            .trimEnd('&', '?')

        val withOverlayParam = if (withoutDesign.contains("overlay=1")) {
            withoutDesign
        } else if (withoutDesign.contains("?")) {
            "$withoutDesign&overlay=1"
        } else {
            "$withoutDesign?overlay=1"
        }

        val sep = if (withOverlayParam.contains("?")) "&" else "?"
        return "$withOverlayParam${sep}design=$design"
    }

    private fun applySelectedOverlayDesign(view: WebView?, design: String) {
        val safeDesign = normalizeDesign(design)
        val js = """
            (function() {
                var activeDesign = "$safeDesign";
                window.__bbdSelectedDesign = activeDesign;
                document.documentElement.setAttribute('data-overlay-design', activeDesign);
                document.body.setAttribute('data-overlay-design', activeDesign);
                document.documentElement.style.setProperty('background', 'transparent', 'important');
                document.documentElement.style.setProperty('background-color', 'transparent', 'important');
                document.body.style.setProperty('background', 'transparent', 'important');
                document.body.style.setProperty('background-color', 'transparent', 'important');
                document.body.style.setProperty('overflow', 'hidden', 'important');

                var designLabels = {
                    'classic': ['classic'],
                    'design1': ['design 1', 'design1'],
                    'design2': ['design 2', 'design2'],
                    'design3': ['design 3', 'design3']
                };
                var targets = designLabels[activeDesign] || ['classic'];
                document.querySelectorAll('button, [role="tab"], .design-btn, .theme-btn').forEach(function(btn) {
                    var txt = (btn.innerText || '').trim().toLowerCase();
                    if (targets.indexOf(txt) !== -1 && btn.getAttribute('aria-selected') !== 'true') {
                        try { btn.click(); } catch (e) {}
                    }
                });

                var tabNames = ['Scorer', 'Overlay', 'Squad', 'Scorecard', 'Career'];
                document.querySelectorAll('button, a, [role="tab"]').forEach(function(el) {
                    var txt = (el.innerText || '').trim();
                    if (tabNames.indexOf(txt) !== -1) {
                        var nav = el.closest('nav, header, [class*="tab"], [class*="nav"]');
                        (nav || el).style.setProperty('display', 'none', 'important');
                    }
                });

                var hidePhrases = [
                    'LIVE OVERLAY DESIGN',
                    'YOUTUBE LIVE STREAM',
                    'STRIKER',
                    'NON-STRIKER',
                    'Change Batter',
                    'WICKET',
                    'NO BALL',
                    'WIDE',
                    'SWIPE OR TAP TO SWAP',
                    '+ Squad / Player'
                ];

                document.querySelectorAll('div, section, header, nav, footer').forEach(function(el) {
                    var t = (el.innerText || '');
                    for (var i = 0; i < hidePhrases.length; i++) {
                        if (t.indexOf(hidePhrases[i]) !== -1) {
                            var rect = el.getBoundingClientRect();
                            if (rect.height > 80 || hidePhrases[i] === 'LIVE OVERLAY DESIGN' || hidePhrases[i] === 'YOUTUBE LIVE STREAM') {
                                el.style.setProperty('display', 'none', 'important');
                            }
                            break;
                        }
                    }
                });
            })();
        """.trimIndent()

        listOf(0L, 400L, 1200L, 2500L).forEach { delay ->
            mainHandler.postDelayed({
                try {
                    view?.evaluateJavascript(js) {
                        refreshOverlayGlFilter()
                    }
                } catch (_: Exception) {
                }
            }, delay)
        }
    }

    private fun buildYouTubeStreamUrl(rawValue: String?, useRtmps: Boolean): String {
        val cleaned = rawValue?.trim().orEmpty()
        if (cleaned.isEmpty()) return ""
        if (cleaned.startsWith("rtmp://", ignoreCase = true) ||
            cleaned.startsWith("rtmps://", ignoreCase = true)
        ) {
            return cleaned
        }
        val normalizedKey = cleaned.trimStart('/')
        val base = if (useRtmps) YOUTUBE_RTMPS_BASE else YOUTUBE_RTMP_BASE
        return "$base$normalizedKey"
    }

    private fun hasPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS && hasPermissions() && isSurfaceReady) {
            startCameraAndStream()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        isSurfaceReady = true
        if (hasPermissions()) {
            startCameraAndStream()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        isSurfaceReady = false
        mainHandler.removeCallbacks(overlaySyncRunnable)
        try {
            if (rtmpCamera2.isStreaming) rtmpCamera2.stopStream()
            if (rtmpCamera2.isOnPreview) rtmpCamera2.stopPreview()
        } catch (_: Exception) {
        }
    }

    private fun startCameraAndStream() {
        val width = 1280
        val height = 720
        val bitrate = 2000 * 1024
        val rotation = CameraHelper.getCameraOrientation(this)

        val audioOk = rtmpCamera2.prepareAudio(128 * 1024, 44100, false)
        val videoOk = rtmpCamera2.prepareVideo(width, height, 30, bitrate, rotation)

        if (!audioOk || !videoOk) {
            statusText.text = "● ENCODER ERR"
            Toast.makeText(this, "Encoder init failed (audio=$audioOk, video=$videoOk)", Toast.LENGTH_LONG).show()
            return
        }

        if (!rtmpCamera2.isOnPreview) {
            rtmpCamera2.startPreview()
        }

        attachOverlayFilterToGl()

        mainHandler.postDelayed({
            if (isSurfaceReady && streamDestinationUrl.isNotEmpty() && !rtmpCamera2.isStreaming) {
                refreshOverlayGlFilter()
                statusText.text = "● CONNECTING..."
                rtmpCamera2.startStream(streamDestinationUrl)
                mainHandler.removeCallbacks(overlaySyncRunnable)
                mainHandler.postDelayed(overlaySyncRunnable, 1500L)
            }
        }, 600L)
    }

    private fun stopAndClose() {
        mainHandler.removeCallbacksAndMessages(null)
        try {
            if (rtmpCamera2.isStreaming) rtmpCamera2.stopStream()
            if (rtmpCamera2.isOnPreview) rtmpCamera2.stopPreview()
        } catch (_: Exception) {
        }
        finish()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
        overlayWebView.destroy()
    }

    override fun onConnectionStarted(url: String) {
        runOnUiThread { statusText.text = "● CONNECTING..." }
    }

    override fun onConnectionSuccess() {
        runOnUiThread {
            statusText.text = "● LIVE ON YOUTUBE"
            statusText.setTextColor(Color.parseColor("#FF5252"))
            refreshOverlayGlFilter()
        }
    }

    override fun onConnectionFailed(reason: String) {
        runOnUiThread {
            if (!triedPlainRtmpFallback && streamDestinationUrl.startsWith("rtmp://")) {
                triedPlainRtmpFallback = true
                streamDestinationUrl = buildYouTubeStreamUrl(activeStreamKey, useRtmps = true)
                statusText.text = "● RETRYING RTMPS..."
                try {
                    rtmpCamera2.stopStream()
                    rtmpCamera2.startStream(streamDestinationUrl)
                } catch (_: Exception) {
                }
                return@runOnUiThread
            }
            statusText.text = "● FAILED: $reason"
            Toast.makeText(this, "Stream failed: $reason", Toast.LENGTH_LONG).show()
            try {
                rtmpCamera2.stopStream()
            } catch (_: Exception) {
            }
        }
    }

    override fun onNewBitrate(bitrate: Long) {}

    override fun onDisconnect() {
        runOnUiThread { statusText.text = "● DISCONNECTED" }
    }

    override fun onAuthError() {
        runOnUiThread {
            statusText.text = "● AUTH ERROR"
            Toast.makeText(this, "YouTube Stream Key rejected", Toast.LENGTH_LONG).show()
        }
    }

    override fun onAuthSuccess() {}
}
