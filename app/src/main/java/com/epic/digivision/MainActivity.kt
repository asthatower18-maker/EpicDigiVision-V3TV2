package com.epic.digivision

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "digivision_android_prefs"
        private const val KEY_TREE_URI = "saved_folder_tree_uri"
    }

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var isExitDialogShowing = false
    private var pendingPrintRequest = false

    private val filePickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback ?: return@registerForActivityResult
            filePathCallback = null

            if (result.resultCode != Activity.RESULT_OK || result.data == null) {
                callback.onReceiveValue(null)
                return@registerForActivityResult
            }

            val data = result.data!!
            val uris = mutableListOf<Uri>()

            val clipData = data.clipData
            if (clipData != null) {
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i).uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }

            callback.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
            if (treeUri == null) return@registerForActivityResult

            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(treeUri, takeFlags)
            } catch (_: SecurityException) {
                try {
                    contentResolver.takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {
                }
            }

            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TREE_URI, treeUri.toString())
                .apply()

            loadFolderTreeToWebView(treeUri, isRefresh = false)
        }

    private fun getSavedTreeUri(): Uri? {
        val raw = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null) ?: return null
        return try {
            Uri.parse(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun loadFolderTreeToWebView(treeUri: Uri, isRefresh: Boolean) {
        Thread {
            val rootDoc = DocumentFile.fromTreeUri(this, treeUri)
            val folderName = rootDoc?.name ?: "Android Folder"
            val filesArray = JSONArray()
            if (rootDoc != null) {
                collectFileMetadataRecursively(rootDoc, "", filesArray)
            }
            val jsonPayload = filesArray.toString()
            val safeName = JSONObject.quote(folderName)
            val jsCallback = if (isRefresh) {
                "window.onAndroidFolderRefreshed && window.onAndroidFolderRefreshed($jsonPayload, $safeName)"
            } else {
                "window.onAndroidFolderSelected && window.onAndroidFolderSelected($jsonPayload, $safeName)"
            }

            runOnUiThread {
                webView.evaluateJavascript(jsCallback, null)
            }
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        webView = WebView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            setInitialScale(100)
        }
        setContentView(webView)

        @Suppress("DEPRECATION")
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
            useWideViewPort = true
            loadWithOverviewMode = false
            textZoom = 100
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (pendingPrintRequest && view != null) {
                    pendingPrintRequest = false
                    createWebPrintJob(view)
                }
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

                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }

                return try {
                    filePickerLauncher.launch(Intent.createChooser(intent, "Select PLT / HPGL / ZIP Files"))
                    true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: android.webkit.JsResult?
            ): Boolean {
                if (isFinishing) {
                    result?.cancel()
                    return true
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("DigiVision")
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { _, _ ->
                        result?.confirm()
                        hideSystemBars()
                    }
                    .setOnCancelListener {
                        result?.cancel()
                        hideSystemBars()
                    }
                    .show()
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackOrCloseRequest()
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
        webView.requestFocus()
    }

    private fun collectFileMetadataRecursively(
        directory: DocumentFile,
        currentPath: String,
        outArray: JSONArray
    ) {
        directory.listFiles().forEach { entry ->
            val entryName = entry.name ?: return@forEach
            val relativePath = if (currentPath.isEmpty()) entryName else "$currentPath/$entryName"

            if (entry.isDirectory) {
                collectFileMetadataRecursively(entry, relativePath, outArray)
            } else if (entry.isFile) {
                val lower = entryName.lowercase()
                if (!lower.endsWith(".plt") &&
                    !lower.endsWith(".hpgl") &&
                    !lower.endsWith(".hpg") &&
                    !lower.endsWith(".zip")
                ) {
                    return@forEach
                }

                val fileObj = JSONObject().apply {
                    put("name", entryName)
                    put("relativePath", relativePath)
                    put("uri", entry.uri.toString())
                }
                outArray.put(fileObj)
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun openFolder() {
            runOnUiThread {
                try {
                    val initialUri = getSavedTreeUri()
                    folderPickerLauncher.launch(initialUri)
                } catch (_: Exception) {
                    webView.evaluateJavascript(
                        "window.onAndroidFolderError && window.onAndroidFolderError('Folder picker is not available on this device.')",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun refreshFolder() {
            runOnUiThread {
                val savedUri = getSavedTreeUri()
                if (savedUri != null) {
                    loadFolderTreeToWebView(savedUri, isRefresh = true)
                } else {
                    try {
                        folderPickerLauncher.launch(null)
                    } catch (_: Exception) {
                        webView.evaluateJavascript(
                            "window.onAndroidFolderError && window.onAndroidFolderError('No folder saved to refresh.')",
                            null
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun readFileText(uriString: String): String {
            return try {
                val uri = Uri.parse(uriString)
                contentResolver.openInputStream(uri)?.use { stream ->
                    stream.bufferedReader().use { it.readText() }
                } ?: ""
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun hasSavedFolder(): Boolean = getSavedTreeUri() != null

        @JavascriptInterface
        fun hasFolderPicker(): Boolean = true
    }

    private fun createWebPrintJob(view: WebView) {
        val printManager = getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return
        val jobName = "${getString(R.string.app_name)} Document"
        val printAdapter = view.createPrintDocumentAdapter(jobName)
        printManager.print(jobName, printAdapter, PrintAttributes.Builder().build())
    }

    private fun handleBackOrCloseRequest() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            showExitConfirmationDialog()
        }
    }

    private fun showExitConfirmationDialog() {
        if (isExitDialogShowing || isFinishing) return
        isExitDialogShowing = true

        AlertDialog.Builder(this)
            .setTitle("Close App?")
            .setMessage("Are you sure you want to close the app?")
            .setPositiveButton("Close") { _, _ ->
                isExitDialogShowing = false
                finish()
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                isExitDialogShowing = false
                dialog.dismiss()
                hideSystemBars()
            }
            .setOnCancelListener {
                isExitDialogShowing = false
                hideSystemBars()
            }
            .setCancelable(true)
            .show()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBackOrCloseRequest()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
