package ru.pinsk.otoplenie

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayOutputStream

/**
 * Калькулятор электроотопления — WebView-приложение.
 * Зависимости: только androidx.documentfile (без appcompat).
 * Страница: app/assets/index.html
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private var pendingZone: String? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    companion object {
        private const val REQ_FOLDER = 1001 // выбор папки (SAF)
        private const val REQ_FILES = 1002  // выбор скриншотов для кнопки "📷"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)

        web.settings.apply {
            javaScriptEnabled = true   // без этого страница не работает
            domStorageEnabled = true   // localStorage: зоны, тариф, журнал
            allowFileAccess = true
            allowContentAccess = true
        }

        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                // страница узнаёт, что мост уже готов
                view?.evaluateJavascript("window.folderPickReady&&window.folderPickReady()", null)
            }
        }

        // БЕЗ ЭТОГО КНОПКА "📷" МОЛЧИТ: в WebView выбор файлов не работает
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return try {
                    startActivityForResult(
                        Intent.createChooser(intent, "Выберите скриншоты"), REQ_FILES)
                    true
                } catch (e: Exception) {
                    filePathCallback = null
                    false
                }
            }
        }

        web.addJavascriptInterface(Bridge(), "AndroidFolder")
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    /** JS -> Android: страница просит открыть выбор папки для зоны zoneId */
    inner class Bridge {
        @JavascriptInterface
        fun pickFolder(zoneId: String) {
            pendingZone = zoneId
            runOnUiThread {
                try {
                    startActivityForResult(
                        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
                } catch (e: Exception) {
                    js("window.folderPickError(${jsStr(zoneId)},'Не удалось открыть выбор папки')")
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILES) {
            // вернуть выбранные скриншоты в <input type="file"> страницы
            val cb = filePathCallback
            filePathCallback = null
            if (cb == null) return
            val uris = ArrayList<Uri>()
            if (data != null) {
                data.data?.let { uris.add(it) }
                data.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let { uris.add(it) }
                    }
                }
            }
            cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
            return
        }
        if (requestCode == REQ_FOLDER) {
            val zone = pendingZone
            pendingZone = null
            val uri = data?.data ?: return // пользователь отменил
            if (zone == null) return
            Thread { sendFolderToPage(uri, zone) }.start()
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    /** Android -> JS: читаем все картинки из папки и передаём в страницу */
    private fun sendFolderToPage(treeUri: Uri, zoneId: String) {
        try {
            contentResolver.takePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}

        val dir = DocumentFile.fromTreeUri(this, treeUri)
        if (dir == null) {
            js("window.folderPickError(${jsStr(zoneId)},'Папка не открылась')")
            return
        }

        val files = dir.listFiles()
            .filter {
                it.isFile && (
                    (it.type?.startsWith("image/")) == true ||
                    it.name?.matches(
                        Regex(".*\\.(jpe?g|png|webp|bmp|gif)", RegexOption.IGNORE_CASE)) == true
                )
            }
            .sortedBy { it.name?.lowercase() ?: "" }

        if (files.isEmpty()) {
            js("window.folderPickError(${jsStr(zoneId)},'В папке нет картинок')")
            return
        }

        var sent = 0
        for (f in files) {
            val payload = readAsBase64(f.uri) ?: continue
            val mime = if (f.type != null) f.type!! else "image/jpeg"
            js("window.addFolderImage(${jsStr(zoneId)},${jsStr(f.name ?: "")},${jsStr(mime)},'${payload}')")
            sent++
        }
        js("window.folderPickDone(${jsStr(zoneId)},$sent)")
    }

    /** Читает картинку, при необходимости уменьшает до 1920 px, отдаёт base64 */
    private fun readAsBase64(uri: Uri): String? {
        val bmp = try {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } catch (_: Exception) { null } ?: return null

        val scaled = downscale(bmp, 1920)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        if (scaled !== bmp) bmp.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun downscale(bmp: Bitmap, maxDim: Int): Bitmap {
        val m = maxOf(bmp.width, bmp.height)
        if (m <= maxDim) return bmp
        val k = maxDim.toFloat() / m
        return Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * k).toInt().coerceAtLeast(1),
            (bmp.height * k).toInt().coerceAtLeast(1),
            true)
    }

    /** Экранирует строку для вставки в JavaScript */
    private fun jsStr(s: String) =
        "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"

    private fun js(code: String) {
        runOnUiThread { web.evaluateJavascript(code, null) }
    }
}
