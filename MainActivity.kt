package com.pharmix.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URLDecoder

/**
 * Pharmix: يستضيف تطبيق الويب (index.html داخل assets) داخل WebView.
 *
 * - التخزين المحلي والكوكيز (للعمل دون اتصال ومزامنة Firebase)
 * - فتح واتساب والاتصال والبريد والرسائل خارج التطبيق
 * - اختيار الملفات (Excel / JSON) وتصدير الملفات إلى مجلد التنزيلات
 * - الكاميرا (مسح الباركود) مع طلب الصلاحية وقت التشغيل
 * - الطباعة عبر خدمة الطباعة في أندرويد (window.print)
 * - زر الرجوع: يمرّر الحدث للصفحة أولًا (window.onAndroidBack) ثم السجل ثم الخروج بضغطتين
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermission: PermissionRequest? = null
    private var pendingStorageAction: (() -> Unit)? = null
    private var lastBackPress = 0L

    // ------------------------------------------------------------ launchers

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult

        try {
            val uris: Array<Uri>? = when {
                result.resultCode != Activity.RESULT_OK -> null
                result.data?.clipData != null -> {
                    val clip = result.data!!.clipData!!
                    Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                }
                result.data?.data != null -> arrayOf(result.data!!.data!!)
                else -> null
            }
            callback.onReceiveValue(uris)
        } catch (_: Exception) {
            callback.onReceiveValue(null)
            toast("تعذر قراءة الملف المحدد")
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val request = pendingWebPermission
        pendingWebPermission = null
        if (request == null) return@registerForActivityResult
        if (granted) {
            request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
        } else {
            request.deny()
            toast("لا يمكن استخدام الكاميرا بدون إذن")
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingStorageAction
        pendingStorageAction = null
        if (granted && action != null) {
            Thread { action() }.start()
        } else if (!granted) {
            toast("يلزم إذن التخزين لحفظ الملفات")
        }
    }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            webView = WebView(this).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            setContentView(webView)

            val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            WebView.setWebContentsDebuggingEnabled(debuggable)

            configureSettings(webView)
            configureClients(webView)
            configureDownloads(webView)
            configureBackNavigation()

            if (savedInstanceState != null) {
                webView.restoreState(savedInstanceState)
            } else {
                webView.loadUrl(START_URL)
            }
        } catch (_: Exception) {
            Toast.makeText(this, "حدث خطأ أثناء تشغيل التطبيق", Toast.LENGTH_LONG).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) webView.onResume()
    }

    override fun onPause() {
        if (::webView.isInitialized) webView.onPause()
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        pendingWebPermission?.deny()
        pendingWebPermission = null
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------- settings

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureSettings(view: WebView) {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }

        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true

            // الصفحة تُحمَّل من file:///android_asset وتتصل بـ Firebase و CDN.
            // التنقل إلى مواقع خارجية محجوب (يُفتح في المتصفح) لذلك هذه الأعلام آمنة نسبيًا.
            allowFileAccess = true
            allowContentAccess = true
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = true

            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = 100 // لا تتأثر الواجهة بحجم خط النظام
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
        }

        view.addJavascriptInterface(AppBridge(), BRIDGE_NAME)
    }

    // -------------------------------------------------------------- clients

    private fun configureClients(view: WebView) {
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                return handleNavigation(uri, request.isForMainFrame)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectBridgeScript(view)
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                // منع انهيار التطبيق عند توقف عملية العرض
                toast("تمت إعادة تشغيل الواجهة")
                recreate()
                return true
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                return try {
                    val intent = try {
                        fileChooserParams?.createIntent()
                    } catch (_: Exception) {
                        null
                    } ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: ActivityNotFoundException) {
                    this@MainActivity.filePathCallback = null
                    toast("لا يوجد تطبيق لإدارة الملفات على الجهاز")
                    false
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            // الكاميرا (مسح الباركود / التصوير) من داخل الصفحة
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val wantsVideo =
                        request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    if (!wantsVideo) {
                        request.deny()
                        return@runOnUiThread
                    }
                    if (hasPermission(Manifest.permission.CAMERA)) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    } else {
                        pendingWebPermission?.deny()
                        pendingWebPermission = request
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }
            }
        }
    }

    /** يقرر هل يُسمح للـ WebView بالتنقل إلى الرابط أم يُفتح خارجيًا. */
    private fun handleNavigation(uri: Uri, isMainFrame: Boolean): Boolean {
        val scheme = (uri.scheme ?: "").lowercase()
        val host = (uri.host ?: "").lowercase()

        // ملفات التطبيق المحلية فقط
        if (scheme == "file") {
            return !uri.toString().startsWith("file:///android_asset/")
        }
        if (scheme == "about" || scheme == "data" || scheme == "blob") return false

        val isWhatsApp = scheme == "whatsapp" ||
            host == "wa.me" || host.endsWith(".wa.me") ||
            host == "whatsapp.com" || host.endsWith(".whatsapp.com")
        val isExternalScheme = scheme in setOf("tel", "mailto", "sms", "intent")
        val isWebPage = scheme == "http" || scheme == "https"

        // الصفحات الخارجية على مستوى الإطار الرئيسي تُفتح في المتصفح،
        // أما الإطارات الفرعية (iframes) والموارد فتبقى داخل الـ WebView
        val openExternally = isWhatsApp || isExternalScheme || (isWebPage && isMainFrame)
        if (!openExternally) return false

        try {
            val intent = if (scheme == "intent") {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).apply {
                    // حماية: لا نسمح لرابط intent بالوصول لمكونات داخلية
                    component = null
                    selector = null
                    addCategory(Intent.CATEGORY_BROWSABLE)
                }
            } else {
                Intent(Intent.ACTION_VIEW, uri)
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            toast(
                if (isWhatsApp) "تطبيق واتساب غير مثبت على الجهاز"
                else "لا يوجد تطبيق مناسب لفتح الرابط"
            )
        } catch (_: Exception) {
            toast("تعذر فتح الرابط الخارجي")
        }
        return true
    }

    // ------------------------------------------------------- injected script

    /** يربط التنزيلات من نوع blob: ويجعل window.print() يعمل. */
    private fun injectBridgeScript(view: WebView?) {
        val js = """
            (function() {
                if (window.__pharmixHooked) return;
                window.__pharmixHooked = true;

                // 1) تنزيل روابط blob: عند الضغط على <a download>
                const origClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    try {
                        if (this.href && this.href.startsWith('blob:') && window.$BRIDGE_NAME) {
                            const fileName = this.getAttribute('download') || 'download';
                            fetch(this.href)
                                .then(r => r.blob())
                                .then(b => {
                                    const reader = new FileReader();
                                    reader.onloadend = function() {
                                        window.$BRIDGE_NAME.saveBase64File(
                                            reader.result,
                                            fileName,
                                            b.type || 'application/octet-stream'
                                        );
                                    };
                                    reader.readAsDataURL(b);
                                });
                            return;
                        }
                    } catch (e) {}
                    return origClick.apply(this, arguments);
                };

                // 2) الطباعة
                window.print = function() {
                    try { window.$BRIDGE_NAME.print(); } catch (e) {}
                };
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    // ------------------------------------------------------------ downloads

    private fun configureDownloads(view: WebView) {
        view.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.isNullOrBlank()) return@DownloadListener

            val fileName = extractFileNameFromDisposition(contentDisposition)
                ?: guessDefaultFileName(mimeType, "download")

            when {
                url.startsWith("data:", ignoreCase = true) ->
                    Thread { saveDataUrlToDownloads(url, fileName, mimeType) }.start()
                url.startsWith("blob:", ignoreCase = true) ->
                    triggerBlobFetchInWebView(url, fileName, mimeType)
                else ->
                    downloadHttpFile(url, userAgent, contentDisposition, mimeType)
            }
        })
    }

    private fun triggerBlobFetchInWebView(blobUrl: String, fileName: String, mimeType: String?) {
        fun esc(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")
        val js = """
            (function() {
                fetch('${esc(blobUrl)}')
                    .then(r => r.blob())
                    .then(b => {
                        const reader = new FileReader();
                        reader.onloadend = function() {
                            if (window.$BRIDGE_NAME) {
                                window.$BRIDGE_NAME.saveBase64File(
                                    reader.result,
                                    '${esc(fileName)}',
                                    b.type || '${esc(mimeType ?: "application/octet-stream")}'
                                );
                            }
                        };
                        reader.readAsDataURL(b);
                    });
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun downloadHttpFile(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        ensureLegacyStorage {
            try {
                val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    setMimeType(mimeType ?: "application/octet-stream")
                    addRequestHeader("User-Agent", userAgent ?: "")
                    CookieManager.getInstance().getCookie(url)
                        ?.let { addRequestHeader("Cookie", it) }
                    setTitle(fileName)
                    setDescription("جاري تحميل الملف...")
                    setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                    )
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(request)
                toast("بدأ تحميل: $fileName")
            } catch (_: Exception) {
                toast("تعذر تحميل الملف")
            }
        }
    }

    private fun saveDataUrlToDownloads(dataUrl: String, fileName: String, mimeType: String?) {
        try {
            val commaIndex = dataUrl.indexOf(',')
            if (commaIndex == -1) return

            val header = dataUrl.substring(0, commaIndex)
            val payload = dataUrl.substring(commaIndex + 1)
            val resolvedMime = mimeType?.takeIf { it.isNotBlank() }
                ?: header.substringAfter("data:", "").substringBefore(";").ifBlank {
                    "application/octet-stream"
                }

            val bytes = if (header.contains(";base64", ignoreCase = true)) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
            }

            writeBytesToDownloads(bytes, fileName, resolvedMime)
        } catch (_: Exception) {
            toast("تعذر حفظ الملف")
        }
    }

    private fun writeBytesToDownloads(bytes: ByteArray, fileName: String, mimeType: String) {
        ensureLegacyStorage {
            val cleanName = sanitizeFileName(
                fileName.ifBlank { guessDefaultFileName(mimeType, "export") }
            )
            val finalMime = when {
                cleanName.endsWith(".xlsx", ignoreCase = true) ->
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                cleanName.endsWith(".json", ignoreCase = true) -> "application/json"
                cleanName.endsWith(".csv", ignoreCase = true) -> "text/csv"
                else -> mimeType
            }

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
                        put(MediaStore.Downloads.MIME_TYPE, finalMime)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    ) ?: throw IllegalStateException("MediaStore insert returned null")

                    contentResolver.openOutputStream(uri)?.use { out: OutputStream ->
                        out.write(bytes)
                        out.flush()
                    } ?: throw IllegalStateException("OutputStream is null")

                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    )
                    if (!dir.exists()) dir.mkdirs()
                    FileOutputStream(File(dir, cleanName)).use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                }
                toast("تم حفظ الملف في التنزيلات: $cleanName", long = true)
            } catch (_: Exception) {
                toast("فشل حفظ الملف في التنزيلات")
            }
        }
    }

    /** على أندرويد 9 وما دون يلزم إذن WRITE_EXTERNAL_STORAGE وقت التشغيل. */
    private fun ensureLegacyStorage(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            action()
            return
        }
        runOnUiThread {
            pendingStorageAction = action
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifBlank { "download" }

    private fun extractFileNameFromDisposition(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val match = Regex("""filename\*?=(?:UTF-8''|")?([^";\r\n]+)""", RegexOption.IGNORE_CASE)
            .find(disposition)
        val raw = match?.groupValues?.getOrNull(1)?.trim()?.trim('"') ?: return null
        return try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: Exception) {
            raw
        }
    }

    private fun guessDefaultFileName(mimeType: String?, base: String): String {
        val ext = when {
            mimeType?.contains("spreadsheetml", ignoreCase = true) == true -> ".xlsx"
            mimeType?.contains("excel", ignoreCase = true) == true -> ".xls"
            mimeType?.contains("json", ignoreCase = true) == true -> ".json"
            mimeType?.contains("csv", ignoreCase = true) == true -> ".csv"
            else -> ""
        }
        return "$base$ext"
    }

    // ------------------------------------------------------------ JS bridge

    /** الاسم AndroidDownloader محفوظ للتوافق مع كود الصفحة الحالي. */
    private inner class AppBridge {
        @JavascriptInterface
        fun saveBase64File(dataUrlOrBase64: String, fileName: String, mimeType: String) {
            // تعمل على خيط خلفي، لذلك لا نلمس الواجهة مباشرة
            if (dataUrlOrBase64.startsWith("data:", ignoreCase = true)) {
                saveDataUrlToDownloads(dataUrlOrBase64, fileName, mimeType)
            } else {
                try {
                    val bytes = Base64.decode(dataUrlOrBase64, Base64.DEFAULT)
                    writeBytesToDownloads(bytes, fileName, mimeType)
                } catch (_: Exception) {
                    toast("تعذر فك ترميز الملف")
                }
            }
        }

        @JavascriptInterface
        fun print() {
            runOnUiThread { printPage() }
        }
    }

    private fun printPage() {
        try {
            val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
            val jobName = getString(R.string.print_job_name)
            pm.print(
                jobName,
                webView.createPrintDocumentAdapter(jobName),
                PrintAttributes.Builder().build()
            )
        } catch (_: Exception) {
            toast("تعذرت الطباعة")
        }
    }

    // ----------------------------------------------------------- navigation

    private fun configureBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 1) أعطِ الصفحة فرصة لإغلاق نافذة/قائمة مفتوحة:
                //    عرّف في الصفحة window.onAndroidBack = () => { ...; return true/false }
                webView.evaluateJavascript(
                    "(function(){try{return !!(window.onAndroidBack&&window.onAndroidBack());}" +
                        "catch(e){return false;}})()"
                ) { consumed ->
                    if (consumed == "true") return@evaluateJavascript
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastBackPress < 2000) {
                            finish()
                        } else {
                            lastBackPress = now
                            toast("اضغط مرة أخرى للخروج")
                        }
                    }
                }
            }
        })
    }

    // -------------------------------------------------------------- helpers

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun toast(message: String, long: Boolean = false) {
        runOnUiThread {
            Toast.makeText(
                this,
                message,
                if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
    }

    private companion object {
        const val START_URL = "file:///android_asset/index.html"
        const val BRIDGE_NAME = "AndroidDownloader"
    }
}
