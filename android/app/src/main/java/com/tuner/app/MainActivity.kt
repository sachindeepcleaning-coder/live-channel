package com.tuner.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewRenderProcess
import android.webkit.WebViewRenderProcessClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.File

class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val pendingSaves = mutableListOf<PendingSave>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var webDestroyed = false
    private var rendererTerminateTask: Runnable? = null

    private data class PendingSave(val name: String, val mime: String, val data: ByteArray)

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        callback?.onReceiveValue(
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        )
    }

    private val writePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val saves = pendingSaves.toList()
        pendingSaves.clear()
        for (save in saves) {
            if (granted) saveToPublicDownloads(save.name, save.mime, save.data)
            else saveToAppDownloads(save.name, save.data)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        web.overScrollMode = View.OVER_SCROLL_NEVER
        root.addView(
            web,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                if (!request.isForMainFrame) return false
                val uri = request.url
                if (uri.host == ASSET_HOST) return false
                return openExternally(uri)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (request.isForMainFrame) {
                    toast("Couldn't load Tuner. Check your connection and reload.")
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                if (web !== view) return true
                val now = SystemClock.elapsedRealtime()
                if (now - restartWindowStart > 60_000) {
                    restartWindowStart = now
                    restartCount = 0
                }
                restartCount++
                destroyWeb()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (restartCount > 2) {
                    toast("Tuner keeps crashing. Please reopen the app.")
                    finish()
                    return true
                }
                toast("Tuner restarted after the page crashed")
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) recreate()
                }, 300)
                return true
            }
        }

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            try {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(web.settings, false)
            } catch (_: Exception) {
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            web.webViewRenderProcessClient = object : WebViewRenderProcessClient() {
                override fun onRenderProcessUnresponsive(
                    view: WebView,
                    renderer: WebViewRenderProcess?
                ) {
                    val task = Runnable {
                        try {
                            renderer?.terminate()
                        } catch (_: Exception) {
                        }
                    }
                    rendererTerminateTask = task
                    mainHandler.postDelayed(task, 8_000)
                }

                override fun onRenderProcessResponsive(
                    view: WebView,
                    renderer: WebViewRenderProcess?
                ) {
                    rendererTerminateTask?.let { mainHandler.removeCallbacks(it) }
                    rendererTerminateTask = null
                }
            }
        }

        web.addJavascriptInterface(Bridge(), "TunerNative")
        web.setDownloadListener(makeDownloadListener())

        val chromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = null
                if (callback == null) return false
                val intent = try {
                    params?.createIntent()
                } catch (_: Exception) {
                    null
                }
                if (intent == null) return false
                filePathCallback = callback
                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    false
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customCallback = callback
                root.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                hideSystemBars()
            }

            override fun onHideCustomView() {
                customView?.let { root.removeView(it) }
                customView = null
                try {
                    customCallback?.onCustomViewHidden()
                } catch (_: Exception) {
                }
                customCallback = null
                showSystemBars()
            }
        }
        web.webChromeClient = chromeClient

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    chromeClient.onHideCustomView()
                    return
                }
                dispatchEscapeToPage { handled ->
                    if (!handled) {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        if (savedInstanceState == null || web.restoreState(savedInstanceState) == null) {
            web.loadUrl(START_URL)
        }
    }

    private fun makeDownloadListener() = DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
        if (url.startsWith("blob:")) {
            saveBlob(url)
            return@DownloadListener
        }
        try {
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                toast("Unsupported download link")
                return@DownloadListener
            }
            val fileName = sanitizeFileName(
                URLUtil.guessFileName(url, contentDisposition, mimeType)
            )
            val request = DownloadManager.Request(uri).apply {
                setMimeType(mimeType)
                addRequestHeader("User-Agent", userAgent)
                setTitle(fileName)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
            }
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            toast("Downloading $fileName")
        } catch (_: Exception) {
            toast("Download failed")
        }
    }

    private fun saveBlob(url: String) {
        val quotedUrl = JSONObject.quote(url)
        val js = "(function(){" +
            "fetch($quotedUrl).then(function(r){return r.blob();}).then(function(b){" +
            "var fr=new FileReader();fr.onload=function(){" +
            "var s=String(fr.result||'');var i=s.indexOf(',');" +
            "if(i>0&&window.TunerNative){TunerNative.saveFile('download',b.type||'application/octet-stream',s.slice(i+1));}" +
            "};fr.readAsDataURL(b);}).catch(function(){});})()"
        try {
            web.evaluateJavascript(js, null)
            toast("Saving download…")
        } catch (_: Exception) {
            toast("Download failed")
        }
    }

    private fun openExternally(uri: Uri): Boolean {
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            toast("No app can open this link")
            true
        }
    }

    private fun dispatchEscapeToPage(after: (Boolean) -> Unit) {
        val js = "(function(){" +
            "window.__tunerEscHandled=false;" +
            "try{document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape',bubbles:true,cancelable:true}));}catch(e){}" +
            "return window.__tunerEscHandled===true;})()"
        var delivered = false
        val timeout = Runnable {
            if (!delivered) {
                delivered = true
                after(false)
            }
        }
        mainHandler.postDelayed(timeout, 1200)
        try {
            web.evaluateJavascript(js) { result ->
                if (!delivered) {
                    delivered = true
                    mainHandler.removeCallbacks(timeout)
                    after(result == "true")
                }
            }
        } catch (_: Exception) {
            if (!delivered) {
                delivered = true
                mainHandler.removeCallbacks(timeout)
                after(false)
            }
        }
    }

    private fun destroyWeb() {
        if (webDestroyed) return
        webDestroyed = true
        try {
            web.removeJavascriptInterface("TunerNative")
        } catch (_: Exception) {
        }
        (web.parent as? ViewGroup)?.removeView(web)
        try {
            web.destroy()
        } catch (_: Exception) {
        }
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun showSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    private inner class Bridge {
        @JavascriptInterface
        fun saveFile(name: String?, mime: String?, base64: String?) {
            if (base64.isNullOrEmpty()) return
            val data = try {
                Base64.decode(base64, Base64.DEFAULT)
            } catch (_: IllegalArgumentException) {
                return
            }
            val safeMime = if (mime.isNullOrBlank()) "application/octet-stream" else mime
            val safeName = withMimeExtension(sanitizeFileName(name), safeMime)
            runOnUiThread { saveBytes(safeName, safeMime, data) }
        }

        @JavascriptInterface
        fun setPlaying(playing: Boolean) {
            runOnUiThread {
                if (playing) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    private fun saveBytes(name: String, mime: String, data: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToMediaStore(name, mime, data)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            saveToPublicDownloads(name, mime, data)
        } else {
            pendingSaves.add(PendingSave(name, mime, data))
            writePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveToMediaStore(name: String, mime: String, data: ByteArray) {
        Thread {
            try {
                val resolver = contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("insert failed")
                resolver.openOutputStream(uri)?.use { it.write(data) }
                    ?: throw IllegalStateException("stream failed")
                val done = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                toast("Saved to Downloads/$name")
            } catch (_: Exception) {
                toast("Could not save file")
            }
        }.start()
    }

    private fun saveToPublicDownloads(name: String, mime: String, data: ByteArray) {
        Thread {
            try {
                val dir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                if (!dir.exists()) dir.mkdirs()
                val file = uniqueFile(dir, name)
                file.writeBytes(data)
                MediaScannerConnection.scanFile(
                    this@MainActivity, arrayOf(file.absolutePath), arrayOf(mime), null
                )
                toast("Saved to Downloads/${file.name}")
            } catch (_: Exception) {
                saveToAppDownloads(name, data)
            }
        }.start()
    }

    private fun saveToAppDownloads(name: String, data: ByteArray) {
        Thread {
            try {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?: File(filesDir, "downloads")
                if (!dir.exists()) dir.mkdirs()
                val file = uniqueFile(dir, name)
                file.writeBytes(data)
                toast("Saved to ${file.absolutePath}")
            } catch (_: Exception) {
                toast("Could not save file")
            }
        }.start()
    }

    private fun sanitizeFileName(name: String?): String {
        var n = (name ?: "download").substringAfterLast('/').substringAfterLast('\\')
        n = n.replace(Regex("[^A-Za-z0-9._ -]"), "_").trim()
        if (n.isEmpty() || n == "." || n == "..") n = "download"
        if (n.length > 120) {
            val dot = n.lastIndexOf('.')
            n = if (dot in 1..100) n.substring(0, 100) + n.substring(dot) else n.take(120)
        }
        return n
    }

    private fun withMimeExtension(name: String, mime: String): String {
        if (name.contains('.')) return name
        val ext = when (mime.substringBefore(';').trim().lowercase()) {
            "application/json", "text/json" -> "json"
            "text/plain" -> "txt"
            "text/html" -> "html"
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "image/svg+xml" -> "svg"
            "video/mp4" -> "mp4"
            "audio/mpeg" -> "mp3"
            "audio/mp4" -> "m4a"
            "application/pdf" -> "pdf"
            "application/zip" -> "zip"
            else -> "bin"
        }
        return "$name.$ext"
    }

    private fun uniqueFile(dir: File, name: String): File {
        var file = File(dir, name)
        if (!file.exists()) return file
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (file.exists()) {
            file = File(dir, "$base ($i)$ext")
            i++
        }
        return file
    }

    private fun toast(message: String) {
        runOnUiThread {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!webDestroyed) web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        if (!webDestroyed) web.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (!webDestroyed) web.onResume()
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mainHandler.removeCallbacksAndMessages(null)
        destroyWeb()
        super.onDestroy()
    }

    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val START_URL = "https://$ASSET_HOST/assets/www/index.html"
        private var restartCount = 0
        private var restartWindowStart = 0L
    }
}
