package com.batandbowldrama.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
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
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.gl.render.filters.AndroidObjectFilterRender
import com.pedro.library.rtmp.RtmpCamera2
import com.pedro.library.view.OpenGlView

class LiveStreamActivity : AppCompatActivity(), ConnectChecker, SurfaceHolder.Callback {

    private lateinit var openGlView: OpenGlView
    private lateinit var overlayWebView: WebView
    private lateinit var rtmpCamera2: RtmpCamera2
    private lateinit var statusText: TextView

    private var rtmpsUrl: String = ""
    private var overlayUrl: String = ""
    private var isSurfaceReady = false

    companion object {
        private const val REQ_PERMISSIONS = 101
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        rtmpsUrl = intent.getStringExtra("RTMPS_URL") ?: ""
        overlayUrl = intent.getStringExtra("OVERLAY_URL")
            ?: "https://billowing-sun-eabf.batandbowldrama.workers.dev/?overlay=1&match=BBDLIVE"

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

        // 2. Middle Layer: Transparent WebView for live scorebug overlay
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
                    // Force transparent document background in case CSS defaults to opaque
                    view?.evaluateJavascript(
                        "document.documentElement.style.background='transparent';" +
                        "document.body.style.background='transparent';",
                        null
                    )
                }
            }
            loadUrl(overlayUrl)
        }
        rootLayout.addView(overlayWebView)

        // 3. Top Layer: Live status & camera controls (FLIP / END LIVE)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 16, 24, 16)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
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
                    Toast.makeText(this@LiveStreamActivity, "Switch failed: ${e.message}", Toast.LENGTH_SHORT).show()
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

    private fun hasPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
               ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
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

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Surface dimensions managed by OpenGlView
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        isSurfaceReady = false
        if (rtmpCamera2.isStreaming) {
            rtmpCamera2.stopStream()
        }
        if (rtmpCamera2.isOnPreview) {
            rtmpCamera2.stopPreview()
        }
    }

    private fun startCameraAndStream() {
        val width = 1280
        val height = 720
        val bitrate = 2500 * 1024
        val rotation = 0 // Landscape stream

        val audioOk = rtmpCamera2.prepareAudio(128 * 1024, 44100, true)
        val videoOk = rtmpCamera2.prepareVideo(width, height, 30, bitrate, rotation)

        if (audioOk && videoOk) {
            if (!rtmpCamera2.isOnPreview) {
                rtmpCamera2.startPreview()
            }

            // Composite the transparent WebView overlay onto the outbound RTMP stream frames
            try {
                val viewFilter = AndroidObjectFilterRender()
                rtmpCamera2.glInterface.setFilter(viewFilter)
                viewFilter.setView(overlayWebView)
            } catch (_: Exception) {
                // Keep camera preview and RTMP stream running even if GL view filter skips
            }

            if (rtmpsUrl.isNotEmpty() && !rtmpCamera2.isStreaming) {
                statusText.text = "● CONNECTING..."
                rtmpCamera2.startStream(rtmpsUrl)
            }
        } else {
            Toast.makeText(this, "Hardware encoder init failed", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopAndClose() {
        try {
            if (rtmpCamera2.isStreaming) rtmpCamera2.stopStream()
            if (rtmpCamera2.isOnPreview) rtmpCamera2.stopPreview()
        } catch (_: Exception) {
        }
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        overlayWebView.destroy()
    }

    // --- ConnectChecker callbacks ---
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
            statusText.text = "● FAILED"
            Toast.makeText(this, "Stream failed: $reason", Toast.LENGTH_LONG).show()
            rtmpCamera2.stopStream()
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
