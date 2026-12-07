package com.batandbowldrama.live

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.gl.render.filters.ViewFilterRender
import com.pedro.library.rtmp.RtmpCamera2
import com.pedro.library.view.OpenGlView

class LiveStreamActivity : AppCompatActivity(), ConnectChecker, SurfaceHolder.Callback {

    private lateinit var openGlView: OpenGlView
    private lateinit var rtmpCamera2: RtmpCamera2
    private lateinit var overlayWebView: WebView
    private lateinit var statusText: TextView
    private lateinit var btnStartStop: Button

    private var rtmpsUrl: String = ""
    private var overlayUrl: String = ""
    private var quality: String = "720p"
    private var isPortrait: Boolean = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        rtmpsUrl = intent.getStringExtra("rtmpsUrl") ?: ""
        overlayUrl = intent.getStringExtra("overlayUrl") ?: ""
        quality = intent.getStringExtra("quality") ?: "720p"
        isPortrait = intent.getBooleanExtra("portrait", false)

        requestedOrientation = if (isPortrait) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. Camera OpenGL Preview Surface
        openGlView = OpenGlView(this)
        openGlView.holder.addCallback(this)
        root.addView(
            openGlView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 2. Transparent Live Scoreboard WebView (Rendered into Video Frames via ViewFilterRender)
        overlayWebView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(WebView.LAYER_TYPE_HARDWARE, null)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
            }
            webViewClient = WebViewClient()
        }
        root.addView(
            overlayWebView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 3. Minimal Top Controls (Status, Flip Cam, End Live)
        val topControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 24, 24, 24)
        }

        statusText = TextView(this).apply {
            text = "● READY"
            setTextColor(Color.YELLOW)
            textSize = 14f
            setPadding(16, 8, 24, 8)
            setBackgroundColor(0x99000000.toInt())
        }

        val btnFlip = Button(this).apply {
            text = "🔄 Flip"
            setOnClickListener {
                try {
                    rtmpCamera2.switchCamera()
                } catch (e: Exception) {
                    Toast.makeText(this@LiveStreamActivity, "Camera switch failed", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnStartStop = Button(this).apply {
            text = "⏹ End Live"
            setBackgroundColor(0xFFDC2626.toInt())
            setTextColor(Color.WHITE)
            setOnClickListener {
                stopAndClose()
            }
        }

        topControls.addView(statusText)
        topControls.addView(btnFlip)
        topControls.addView(btnStartStop)

        root.addView(
            topControls,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
        )

        setContentView(root)

        rtmpCamera2 = RtmpCamera2(openGlView, this)
        overlayWebView.loadUrl(overlayUrl)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        startPreviewAndBroadcast()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (rtmpCamera2.isStreaming) rtmpCamera2.stopStream()
        if (rtmpCamera2.isOnPreview) rtmpCamera2.stopPreview()
    }

    private fun startPreviewAndBroadcast() {
        val width = if (quality == "1080p") 1920 else 1280
        val height = if (quality == "1080p") 1080 else 720
        val bitrate = if (quality == "1080p") 6000 * 1024 else 3500 * 1024
        val rotation = if (isPortrait) 90 else 0

        val audioOk = rtmpCamera2.prepareAudio(128 * 1024, 44100, true)
        val videoOk = rtmpCamera2.prepareVideo(width, height, 30, bitrate, rotation)

        if (audioOk && videoOk) {
            rtmpCamera2.startPreview()

            // Burn the transparent WebView overlay onto the live YouTube stream frames
            val viewFilter = ViewFilterRender()
            rtmpCamera2.glInterface.setFilter(viewFilter)
            viewFilter.setTargetView(overlayWebView)

            if (rtmpsUrl.isNotEmpty() && !rtmpCamera2.isStreaming) {
                statusText.text = "● CONNECTING..."
                rtmpCamera2.startStream(rtmpsUrl)
            }
        } else {
            Toast.makeText(this, "Hardware encoder init failed", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopAndClose() {
        if (rtmpCamera2.isStreaming) rtmpCamera2.stopStream()
        if (rtmpCamera2.isOnPreview) rtmpCamera2.stopPreview()
        finish()
    }

    override fun onConnectionStarted(url: String) {
        runOnUiThread { statusText.text = "● CONNECTING YOUTUBE..." }
    }

    override fun onConnectionSuccess() {
        runOnUiThread {
            statusText.text = "🔴 LIVE ON YOUTUBE"
            statusText.setTextColor(Color.RED)
            Toast.makeText(this, "YouTube Live Started!", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onConnectionFailed(reason: String) {
        runOnUiThread {
            statusText.text = "✕ FAILED: $reason"
            Toast.makeText(this, "Stream failed: $reason", Toast.LENGTH_LONG).show()
        }
    }

    override fun onNewBitrate(bitrate: Long) {}

    override fun onDisconnect() {
        runOnUiThread {
            statusText.text = "● DISCONNECTED"
            statusText.setTextColor(Color.YELLOW)
        }
    }

    override fun onAuthError() {
        runOnUiThread {
            statusText.text = "✕ INVALID STREAM KEY"
            Toast.makeText(this, "YouTube Stream Key Auth Error", Toast.LENGTH_LONG).show()
        }
    }

    override fun onAuthSuccess() {}
}
