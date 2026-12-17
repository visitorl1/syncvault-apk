package com.syncvault.app

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.webkit.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.webkit.WebViewAssetLoader
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private val safLock = Any()

    private val prefs by lazy { getSharedPreferences("syncvault_prefs", MODE_PRIVATE) }
    private var pendingUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingTempExportName: String? = null
    private var pendingTempExportHash: String? = null
    private var tempWriteFile: File? = null
    private var tempExportFile: File? = null

    private val storageDirLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            takePersistPerm(uri)
            prefs.edit().putString("storage_tree_uri", uri.toString()).apply()
            val dir = DocumentFile.fromTreeUri(this, uri)
            val dirName = dir?.name ?: "已选文件夹"
            val diskJson = readIndexInternal()
            val js = "window.onNativeStorageDirPicked(${JSONObject.quote(dirName)}, ${if (diskJson.isNotEmpty()) JSONObject.quote(diskJson) else "null"})"
            runOnUiThread { webView.evaluateJavascript(js, null) }
        }
    }

    private val exportDirLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            takePersistPerm(uri)
            prefs.edit().putString("export_tree_uri", uri.toString()).apply()
            val dir = DocumentFile.fromTreeUri(this, uri)
            val dirName = dir?.name ?: "已选导出目录"
            val hash = pendingTempExportHash
            val fname = pendingTempExportName
            pendingTempExportHash = null
            pendingTempExportName = null
            if (hash != null && fname != null) {
                val ok = exportBlobInternal(hash, fname)
                val msg = if (ok) "已保存到文件夹「$dirName/$fname」" else "保存失败"
                runOnUiThread { webView.evaluateJavascript("window.onNativeToast(${JSONObject.quote(msg)})", null) }
            } else {
                runOnUiThread { webView.evaluateJavascript("window.onNativeExportDirPicked(${JSONObject.quote(dirName)})", null) }
            }
        } else {
            pendingTempExportHash = null
            pendingTempExportName = null
        }
    }

    private val fileChooserLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = pendingUploadCallback
            pendingUploadCallback = null
            if (cb == null) return@registerForActivityResult
            if (result.resultCode != RESULT_OK || result.data == null) {
                cb.onReceiveValue(null)
                return@registerForActivityResult
            }
            val data = result.data!!
            val uris = mutableListOf<Uri>()
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }
            cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        }

    private val qrLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents != null) {
            val js = "window.onNativeQrScanned(${JSONObject.quote(result.contents)})"
            runOnUiThread { webView.evaluateJavascript(js, null) }
        }
    }

    private fun takePersistPerm(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Exception) {}
    }

    private fun getTreeDoc(key: String): DocumentFile? {
        val s = prefs.getString(key, null) ?: return null
        return try {
            val uri = Uri.parse(s)
            val doc = DocumentFile.fromTreeUri(this, uri)
            if (doc != null && doc.canRead()) doc else null
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateSubDir(parent: DocumentFile, name: String): DocumentFile? {
        return parent.findFile(name)?.takeIf { it.isDirectory } ?: parent.createDirectory(name)
    }

    private fun findBlobFile(blobsDir: DocumentFile, hash: String): DocumentFile? {
        return blobsDir.findFile(hash)
            ?: blobsDir.listFiles().firstOrNull { it.isFile && it.name?.startsWith(hash) == true }
    }

    private fun readIndexInternal(): String {
        synchronized(safLock) {
            val root = getTreeDoc("storage_tree_uri") ?: return ""
            val idx = root.findFile("notes_index.json") ?: return ""
            return try {
                contentResolver.openInputStream(idx.uri)?.use { it.bufferedReader().readText() } ?: ""
            } catch (_: Exception) { "" }
        }
    }

    private fun writeIndexInternal(json: String): Boolean {
        synchronized(safLock) {
            val root = getTreeDoc("storage_tree_uri") ?: return false
            return try {
                root.findFile("notes_index.json")?.delete()
                val file = root.createFile("application/json", "notes_index.json") ?: return false
                contentResolver.openOutputStream(file.uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                true
            } catch (_: Exception) { false }
        }
    }

    private fun exportBlobInternal(hash: String, filename: String): Boolean {
        synchronized(safLock) {
            val exportRoot = getTreeDoc("export_tree_uri") ?: return false
            val storageRoot = getTreeDoc("storage_tree_uri") ?: return false
            val blobsDir = storageRoot.findFile("blobs") ?: return false
            val src = findBlobFile(blobsDir, hash) ?: return false
            return try {
                exportRoot.findFile(filename)?.delete()
                val dst = exportRoot.createFile("application/octet-stream", filename) ?: return false
                contentResolver.openInputStream(src.uri)?.use { inp ->
                    contentResolver.openOutputStream(dst.uri)?.use { out ->
                        inp.copyTo(out)
                    }
                }
                true
            } catch (_: Exception) { false }
        }
    }

    inner class NativeVaultBridge {
        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun getStorageDirName(): String = getTreeDoc("storage_tree_uri")?.name ?: ""

        @JavascriptInterface
        fun getExportDirName(): String = getTreeDoc("export_tree_uri")?.name ?: ""

        @JavascriptInterface
        fun pickStorageDir() {
            runOnUiThread { storageDirLauncher.launch(null) }
        }

        @JavascriptInterface
        fun pickExportDir() {
            runOnUiThread { exportDirLauncher.launch(null) }
        }

        @JavascriptInterface
        fun readIndexJson(): String = readIndexInternal()

        @JavascriptInterface
        fun writeIndexJson(json: String): Boolean = writeIndexInternal(json)

        @JavascriptInterface
        fun hasBlob(hash: String): Boolean {
            synchronized(safLock) {
                val root = getTreeDoc("storage_tree_uri") ?: return false
                val blobs = root.findFile("blobs") ?: return false
                return findBlobFile(blobs, hash) != null
            }
        }

        @JavascriptInterface
        fun listBlobHashes(): String {
            synchronized(safLock) {
                val arr = JSONArray()
                val root = getTreeDoc("storage_tree_uri") ?: return arr.toString()
                val blobs = root.findFile("blobs") ?: return arr.toString()
                blobs.listFiles().forEach { f ->
                    val n = f.name ?: return@forEach
                    if (f.isFile && n.length >= 64) {
                        arr.put(n.substring(0, 64))
                    }
                }
                return arr.toString()
            }
        }

        @JavascriptInterface
        fun deleteBlob(hash: String): Boolean {
            synchronized(safLock) {
                val root = getTreeDoc("storage_tree_uri") ?: return false
                val blobs = root.findFile("blobs") ?: return false
                return findBlobFile(blobs, hash)?.delete() ?: false
            }
        }

        @JavascriptInterface
        fun beginWriteBlob(hash: String): Boolean {
            return try {
                val f = File(cacheDir, "up_$hash.tmp")
                if (f.exists()) f.delete()
                tempWriteFile = f
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun appendWriteBlob(b64: String): Boolean {
            return try {
                val f = tempWriteFile ?: return false
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                FileOutputStream(f, true).use { it.write(bytes) }
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun finishWriteBlob(hash: String): Boolean {
            synchronized(safLock) {
                val f = tempWriteFile ?: return false
                tempWriteFile = null
                return try {
                    val root = getTreeDoc("storage_tree_uri") ?: return false
                    val blobs = getOrCreateSubDir(root, "blobs") ?: return false
                    if (findBlobFile(blobs, hash) == null) {
                        val doc = blobs.createFile("application/octet-stream", hash) ?: return false
                        f.inputStream().use { inp ->
                            contentResolver.openOutputStream(doc.uri)?.use { out -> inp.copyTo(out) }
                        }
                    }
                    f.delete()
                    true
                } catch (_: Exception) {
                    f.delete()
                    false
                }
            }
        }

        @JavascriptInterface
        fun exportBlobByHash(hash: String, filename: String): String {
            val exportRoot = getTreeDoc("export_tree_uri")
            if (exportRoot == null) {
                pendingTempExportHash = hash
                pendingTempExportName = filename
                runOnUiThread { exportDirLauncher.launch(null) }
                return "PICKING"
            }
            return if (exportBlobInternal(hash, filename)) "OK:${exportRoot.name}/$filename" else "ERR"
        }

        @JavascriptInterface
        fun beginTempExport(): Boolean {
            val f = File(cacheDir, "exp_tmp.bin")
            if (f.exists()) f.delete()
            tempExportFile = f
            return true
        }

        @JavascriptInterface
        fun appendTempExport(b64: String): Boolean {
            return try {
                val f = tempExportFile ?: return false
                FileOutputStream(f, true).use { it.write(Base64.decode(b64, Base64.DEFAULT)) }
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun finishTempExport(filename: String): String {
            synchronized(safLock) {
                val f = tempExportFile ?: return "ERR"
                tempExportFile = null
                val exportRoot = getTreeDoc("export_tree_uri") ?: return "NEED_DIR"
                return try {
                    exportRoot.findFile(filename)?.delete()
                    val dst = exportRoot.createFile("application/octet-stream", filename) ?: return "ERR"
                    f.inputStream().use { inp ->
                        contentResolver.openOutputStream(dst.uri)?.use { out -> inp.copyTo(out) }
                    }
                    f.delete()
                    "OK:${exportRoot.name}/$filename"
                } catch (_: Exception) {
                    f.delete()
                    "ERR"
                }
            }
        }

        @JavascriptInterface
        fun scanQrCode() {
            runOnUiThread {
                val opts = ScanOptions().apply {
                    setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    setPrompt("对准电脑端 SyncVault 二维码")
                    setBeepEnabled(false)
                    setOrientationLocked(false)
                }
                qrLauncher.launch(opts)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            mediaPlaybackRequiresUserGesture = false
        }

        webView.addJavascriptInterface(NativeVaultBridge(), "AndroidVault")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (url.host == "appassets.androidplatform.net" && url.path?.startsWith("/native-blob/") == true) {
                    val hash = url.path!!.removePrefix("/native-blob/")
                    val headers = mapOf("Access-Control-Allow-Origin" to "*")
                    synchronized(safLock) {
                        val root = getTreeDoc("storage_tree_uri")
                        val blobs = root?.findFile("blobs")
                        val file = if (blobs != null) findBlobFile(blobs, hash) else null
                        if (file != null) {
                            try {
                                val stream = contentResolver.openInputStream(file.uri)
                                if (stream != null) {
                                    return WebResourceResponse("application/octet-stream", null, 200, "OK", headers, stream)
                                }
                            } catch (_: Exception) {}
                        }
                    }
                    return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, ByteArrayInputStream(ByteArray(0)))
                }
                return assetLoader.shouldInterceptRequest(url)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                pendingUploadCallback?.onReceiveValue(null)
                pendingUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams.createIntent()
                    if (fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    pendingUploadCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : 'exit'") { res ->
                    if (res != null && res.contains("exit")) {
                        finish()
                    }
                }
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }
}
