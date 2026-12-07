package com.batandbowldrama.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val appUrl = "https://billowing-sun-eabf.batandbowldrama.workers.dev/"

    private var pendingRtmpsUrl: String? = null
    private var pendingOverlayUrl: String? = null
    private var pendingQuality: String = "720p"
    private var pendingPortrait: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val camOk = perms[Manifest.permission.CAMERA] == true
        val micOk = perms[Manifest.permission.RECORD_AUDIO] == true
        if (camOk && micOk && pendingRtmpsUrl != null && pendingOverlayUrl != null) {
            launchStreamer(pendingRtmpsUrl!!, pendingOverlayUrl!!, pendingQuality, pendingPortrait)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                request.grant(request.resources)
            }
        }

        webView.addJavascriptInterface(AndroidStreamerBridge(), "AndroidStreamer")
        webView.loadUrl(appUrl)
    }

    private fun launchStreamer(rtmpsUrl: String, overlayUrl: String, quality: String, portrait: Boolean) {
        val intent = Intent(this, LiveStreamActivity::class.java).apply {
            putExtra("rtmpsUrl", rtmpsUrl)
            putExtra("overlayUrl", overlayUrl)
            putExtra("quality", quality)
            putExtra("portrait", portrait)
        }
        startActivity(intent)
    }

    inner class AndroidStreamerBridge {
        @JavascriptInterface
        fun startStream(rtmpsUrl: String, overlayUrl: String, quality: String, portrait: Boolean) {
            runOnUiThread {
                val camGranted = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val micGranted = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (camGranted && micGranted) {
                    launchStreamer(rtmpsUrl, overlayUrl, quality, portrait)
                } else {
                    pendingRtmpsUrl = rtmpsUrl
                    pendingOverlayUrl = overlayUrl
                    pendingQuality = quality
                    pendingPortrait = portrait
                    permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
                }
            }
        }

        @JavascriptInterface
        fun stopStream() {
            // Handled inside LiveStreamActivity UI
        }

        @JavascriptInterface
        fun switchCamera() {
            // Handled inside LiveStreamActivity UI
        }
    }
}
