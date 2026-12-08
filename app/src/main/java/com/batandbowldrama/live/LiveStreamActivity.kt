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
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.library.rtmp.RtmpCamera2
import com.pedro.library.view.OpenGlView

class LiveStreamActivity : AppCompatActivity(), ConnectChecker, SurfaceHolder.Callback {

    private lateinit var openGlView: OpenGlView
    private lateinit var overlayWebView: WebView
    private lateinit var rtmpCamera2: RtmpCamera2
    private lateinit var statusText: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeStreamKey: String = ""
    private var streamDestinationUrl: String = ""
    private var overlayUrl: String = ""
    private var isSurfaceReady = false
    private var triedPlainRtmpFallback = false

    companion object {
        private const val REQ_PERMISSIONS = 101
        private const val PREFS_NAME = "bbd_live_prefs"
        private const val KEY_SAVED_STREAM = "saved_stream_key"
        private const val DEFAULT_FALLBACK_KEY = "8r32-m172-hxcs-tu6x-44cu"
        private const val YOUTUBE_RTMPS_BASE = "rtmps://a.rtmp.youtube.com/live2/"
        private const val YOUTUBE_RTMP_BASE = "rtmp://a.rtmp.youtube.com/live2/"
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

        val baseOverlayUrl = intent.getStringExtra("OVERLAY_URL")
            ?: "https://billowing-sun-eabf.batandbowldrama.workers.dev/?overlay=1&match=BBDLIVE"
        overlayUrl = if (baseOverlayUrl.contains("overlay=1")) {
            baseOverlayUrl
        } else if (baseOverlayUrl.contains("?")) {
            "$baseOverlayUrl&overlay=1"
        } else {
            "$baseOverlayUrl?overlay=1"
        }

        val rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. Bottom Layer: OpenGlView for live Camera2 preview & encoding
        openGlView = OpenGlView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout.addView(openGlView)

        // 2. Middle Layer: Transparent WebView loading your live overlay URL
        overlayWebView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    applyOverlayTabChromeFilter(view)
                }
            }
            loadUrl(overlayUrl)
        }
        rootLayout.addView(overlayWebView)

        // 3. Top Layer: Live status & camera controls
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

    private fun applyOverlayTabChromeFilter(view: WebView?) {
        val js = """
            (function() {
                if (window.__bbdOverlayTabFilterInstalled) {
                    if (window.__bbdRunOverlayTabFilter) window.__bbdRunOverlayTabFilter();
                    return;
                }
                window.__bbdOverlayTabFilterInstalled = true;

                window.__bbdRunOverlayTabFilter = function() {
                    document.documentElement.style.setProperty('background', 'transparent', 'important');
                    document.documentElement.style.setProperty('background-color', 'transparent', 'important');
                    document.body.style.setProperty('background', 'transparent', 'important');
                    document.body.style.setProperty('background-color', 'transparent', 'important');
                    document.body.style.setProperty('overflow', 'hidden', 'important');

                    var hiddenPhrases = [
                        'LIVE OVERLAY DESIGN',
                        'YOUTUBE LIVE STREAM',
                        'STRIKER',
                        'NON-STRIKER',
                        'Change Batter',
                        'WICKET',
                        'NO BALL',
                        'WIDE'
                    ];

                    var tabNames = ['Scorer', 'Overlay', 'Squad', 'Scorecard', 'Career'];
                    document.querySelectorAll('button, a, [role="tab"]').forEach(function(el) {
                        var txt = (el.innerText || '').trim();
                        if (tabNames.indexOf(txt) !== -1) {
                            var bar = el.closest('nav, header, [class*="tab"], [class*="nav"]');
                            if (bar) {
                                bar.style.setProperty('display', 'none', 'important');
                            } else {
                                el.style.setProperty('display', 'none', 'important');
                            }
                        }
                    });

                    document.querySelectorAll('div, section, header, nav, footer').forEach(function(el) {
                        var txt = (el.innerText || '');
                        for (var i = 0; i < hiddenPhrases.length; i++) {
                            if (txt.indexOf(hiddenPhrases[i]) !== -1) {
                                var rect = el.getBoundingClientRect();
                                if (rect.height > 70 || hiddenPhrases[i] === 'LIVE OVERLAY DESIGN' || hiddenPhrases[i] === 'YOUTUBE LIVE STREAM') {
                                    el.style.setProperty('display', 'none', 'important');
                                }
                            }
                        }
                    });
                };

                window.__bbdRunOverlayTabFilter();
                var obs = new MutationObserver(function() {
                    window.__bbdRunOverlayTabFilter();
                });
                obs.observe(document.body, { childList: true, subtree: true });
            })();
        """.trimIndent()

        listOf(0L, 400L, 1200L, 2500L).forEach { delay ->
            mainHandler.postDelayed({
                try {
                    view?.evaluateJavascript(js, null)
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

        mainHandler.postDelayed({
            if (isSurfaceReady && streamDestinationUrl.isNotEmpty() && !rtmpCamera2.isStreaming) {
                statusText.text = "● CONNECTING..."
                rtmpCamera2.startStream(streamDestinationUrl)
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
