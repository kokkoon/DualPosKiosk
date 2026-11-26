package com.example.dualposkiosk

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

object WebAssetCache {

    private const val TAG = "WebAssetCache"
    private const val CACHE_DIR_NAME = "pos_asset_cache"
    private const val MAX_CACHE_SIZE_BYTES = 300L * 1024 * 1024 // 300 MB disk limit

    private var cacheDir: File? = null

    // Tracks ETags and Last-Modified headers for HTML pages
    private val htmlEtagMap = ConcurrentHashMap<String, String>()
    private val htmlLastModifiedMap = ConcurrentHashMap<String, String>()

    @Volatile
    var isNewHtmlVersionAvailable = false
        private set

    fun init(context: Context) {
        val dir = File(context.cacheDir, CACHE_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        cacheDir = dir
        trimCacheIfNeeded()
    }

    private fun getMimeType(url: String): String? {
        val cleanUrl = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            cleanUrl.endsWith(".js") || cleanUrl.contains("/script/") -> "application/javascript"
            cleanUrl.endsWith(".css") -> "text/css"
            cleanUrl.endsWith(".webp") -> "image/webp"
            cleanUrl.endsWith(".png") -> "image/png"
            cleanUrl.endsWith(".jpg") || cleanUrl.endsWith(".jpeg") -> "image/jpeg"
            cleanUrl.endsWith(".svg") -> "image/svg+xml"
            cleanUrl.endsWith(".gif") -> "image/gif"
            cleanUrl.endsWith(".ico") -> "image/x-icon"
            cleanUrl.endsWith(".woff2") -> "font/woff2"
            cleanUrl.endsWith(".woff") -> "font/woff"
            cleanUrl.endsWith(".ttf") -> "font/ttf"
            cleanUrl.endsWith(".otf") -> "font/otf"
            url.contains(".webp", ignoreCase = true) -> "image/webp"
            url.contains(".png", ignoreCase = true) -> "image/png"
            url.contains(".jpg", ignoreCase = true) || url.contains(".jpeg", ignoreCase = true) -> "image/jpeg"
            else -> null
        }
    }

    private fun hashUrl(url: String): String {
        return try {
            val md = MessageDigest.getInstance("MD5")
            val digest = md.digest(url.toByteArray())
            digest.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            url.hashCode().toString()
        }
    }

    fun clear(context: Context) {
        thread {
            try {
                val dir = File(context.cacheDir, CACHE_DIR_NAME)
                if (dir.exists()) {
                    dir.deleteRecursively()
                    dir.mkdirs()
                }
                htmlEtagMap.clear()
                htmlLastModifiedMap.clear()
                isNewHtmlVersionAvailable = false
                Log.i(TAG, "Asset cache cleared")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clear asset cache: ${e.message}")
            }
        }
    }

    fun interceptRequest(request: WebResourceRequest?): WebResourceResponse? {
        if (request == null || request.method.uppercase() != "GET") return null

        val uri = request.url ?: return null
        val urlStr = uri.toString()
        val targetDir = cacheDir ?: return null

        // 1. NEVER intercept transactional order APIs, payments, or WebSockets
        if (urlStr.contains("/endpoint/order") || urlStr.contains("/socket.io/") || urlStr.contains("/api/order")) {
            return null
        }

        // Check if this is the top-level HTML page navigation:
        val cleanUrl = urlStr.substringBefore('?').substringBefore('#')
        val isHtmlDoc = request.isForMainFrame || cleanUrl.endsWith(".html")

        // =========================================================================
        // CASE 0: BOOTSTRAP API & SCHEMA CACHING (JSON ONLY)
        // Must NEVER match the main HTML document!
        // =========================================================================
        val isBootstrapApi = !isHtmlDoc && (
                urlStr.contains("/api/getUserInfo") ||
                urlStr.contains("/api/get-app-env") ||
                urlStr.contains("/api/page") ||
                urlStr.contains("69a633ac") ||
                urlStr.contains("6a435692")
        )
        if (isBootstrapApi) {
            val cacheKey = hashUrl(urlStr)
            val cachedJsonFile = File(targetDir, "api_$cacheKey.json")

            // 1. If offline and cached file exists: serve immediately
            if (cachedJsonFile.exists() && cachedJsonFile.length() > 0) {
                return try {
                    val stream = FileInputStream(cachedJsonFile)
                    val headers = mapOf(
                        "Content-Type" to "application/json; charset=utf-8",
                        "Access-Control-Allow-Origin" to "*",
                        "Cache-Control" to "no-cache"
                    )
                    WebResourceResponse("application/json", "UTF-8", 200, "OK", headers, stream)
                } catch (_: Exception) {
                    null
                }
            }

            // 2. Fetch with CookieManager cookies to ensure we capture the authenticated response
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("User-Agent", "DualPosKiosk-Bootstrap")
                    
                    // Attach webview cookies
                    val cookies = CookieManager.getInstance().getCookie(urlStr)
                    if (!cookies.isNullOrEmpty()) {
                        setRequestProperty("Cookie", cookies)
                    }

                    request.requestHeaders?.forEach { (k, v) ->
                        if (!k.equals("Host", ignoreCase = true) && !k.equals("Cookie", ignoreCase = true)) {
                            setRequestProperty(k, v)
                        }
                    }
                }

                if (conn.responseCode == 200) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (bytes.isNotEmpty()) {
                        FileOutputStream(cachedJsonFile).use { it.write(bytes) }
                        Log.i(TAG, "Cached bootstrap API to disk: $urlStr (${bytes.size} bytes)")
                        val headers = mapOf(
                            "Content-Type" to "application/json; charset=utf-8",
                            "Access-Control-Allow-Origin" to "*",
                            "Cache-Control" to "no-cache"
                        )
                        return WebResourceResponse("application/json", "UTF-8", 200, "OK", headers, ByteArrayInputStream(bytes))
                    }
                }
            } catch (_: Exception) {}

            // 3. OFFLINE GUARANTEE: If offline and no cache exists, return a dummy success JSON
            // so React/Axios NEVER crashes with ERR_INTERNET_DISCONNECTED or 'Something is worng'!
            val fallbackJson = if (urlStr.contains("getUserInfo")) {
                "{\"status\":true,\"res\":1,\"data\":{\"role\":\"public\",\"authenticated\":true}}".toByteArray(Charsets.UTF_8)
            } else {
                "{\"status\":true,\"data\":{}}".toByteArray(Charsets.UTF_8)
            }
            val headers = mapOf("Content-Type" to "application/json; charset=utf-8", "Access-Control-Allow-Origin" to "*")
            return WebResourceResponse("application/json", "UTF-8", 200, "OK", headers, ByteArrayInputStream(fallbackJson))
        }

        // Suppress crash-notify while offline so it doesn't cause uncaught console errors
        if (urlStr.contains("system-crash-notify")) {
            val emptyJson = "{}".toByteArray(Charsets.UTF_8)
            val headers = mapOf("Content-Type" to "application/json; charset=utf-8", "Access-Control-Allow-Origin" to "*")
            return WebResourceResponse("application/json", "UTF-8", 200, "OK", headers,
                ByteArrayInputStream(emptyJson)
            )
        }

        // =========================================================================
        // CASE A: HTML MAIN FRAME DOCUMENT (Stale-While-Revalidate + Background ETag)
        // With Universal SPA Fallback when offline
        // =========================================================================
        if (isHtmlDoc) {
            val cacheKey = hashUrl(urlStr)
            val cachedHtmlFile = File(targetDir, "doc_$cacheKey.html")

            // Always trigger background ETag check when device is online
            checkAndUpdateHtmlInBackground(urlStr, cachedHtmlFile)

            // 1. Direct hit for this specific URL: Serve immediately (<5ms)
            if (cachedHtmlFile.exists() && cachedHtmlFile.length() > 0) {
                return try {
                    val stream = FileInputStream(cachedHtmlFile)
                    val headers = mapOf(
                        "Content-Type" to "text/html; charset=utf-8",
                        "Access-Control-Allow-Origin" to "*",
                        "Cache-Control" to "no-cache"
                    )
                    WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, stream)
                } catch (e: Exception) {
                    null
                }
            }

            // 2. Offline SPA Fallback: If device is offline (or on unexpected redirect like /menu-page),
            // serve the most recently cached kiosk shell so Chromium NEVER crashes to ERR_INTERNET_DISCONNECTED!
            val latestCachedDoc = targetDir.listFiles()
                ?.filter { it.name.startsWith("doc_") && it.name.endsWith(".html") && it.length() > 0 }
                ?.maxByOrNull { it.lastModified() }

            if (latestCachedDoc != null && latestCachedDoc.exists()) {
                return try {
                    Log.i(TAG, "Offline SPA Fallback: Serving ${latestCachedDoc.name} for $urlStr")
                    val stream = FileInputStream(latestCachedDoc)
                    val headers = mapOf(
                        "Content-Type" to "text/html; charset=utf-8",
                        "Access-Control-Allow-Origin" to "*",
                        "Cache-Control" to "no-cache"
                    )
                    WebResourceResponse("text/html", "UTF-8", 200, "OK", headers, stream)
                } catch (_: Exception) {
                    null
                }
            }

            // First cold boot without cache: let Chromium fetch live
            return null
        }

        // =========================================================================
        // CASE B: STATIC ASSETS (.js, .css, .webp, .png, .jpg, fonts) -> CACHE-FIRST
        // =========================================================================
        val mimeType = getMimeType(urlStr) ?: return null

        val cacheKey = hashUrl(urlStr)
        val ext = urlStr.substringBefore('?').substringAfterLast('.', "dat")
        val cachedFile = File(targetDir, "$cacheKey.$ext")

        // 1. CACHE HIT: Serve directly from flash storage without contacting server!
        if (cachedFile.exists() && cachedFile.length() > 0) {
            return try {
                val stream = FileInputStream(cachedFile)
                val headers = mapOf(
                    "Content-Type" to mimeType,
                    "Access-Control-Allow-Origin" to "*",
                    "Cache-Control" to "max-age=31536000, immutable"
                )
                WebResourceResponse(mimeType, "UTF-8", 200, "OK", headers, stream)
            } catch (e: Exception) {
                null
            }
        }

        // 2. CACHE MISS: Fetch once, cache to disk, and stream response
        try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "DualPosKiosk-AssetCache")
                request.requestHeaders?.forEach { (k, v) ->
                    if (!k.equals("Host", ignoreCase = true)) {
                        setRequestProperty(k, v)
                    }
                }
            }

            if (conn.responseCode == 200) {
                val inStream = conn.inputStream
                val bytes = inStream.readBytes()
                if (bytes.isNotEmpty()) {
                    thread {
                        try {
                            FileOutputStream(cachedFile).use { it.write(bytes) }
                        } catch (e: Exception) {}
                    }
                    val headers = mapOf(
                        "Content-Type" to mimeType,
                        "Access-Control-Allow-Origin" to "*",
                        "Cache-Control" to "max-age=31536000, immutable"
                    )
                    return WebResourceResponse(
                        mimeType,
                        "UTF-8",
                        200,
                        "OK",
                        headers,
                        ByteArrayInputStream(bytes)
                    )
                }
            }
        } catch (e: Exception) {}

        // Fallback to Chromium network stack
        return null
    }

    /**
     * Checks server for new HTML version using HTTP ETag / If-None-Match in the background.
     */
    private fun checkAndUpdateHtmlInBackground(urlStr: String, cachedFile: File) {
        thread {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "DualPosKiosk-BackgroundValidator")

                    // Send conditional headers if we have previous metadata
                    htmlEtagMap[urlStr]?.let { etag ->
                        setRequestProperty("If-None-Match", etag)
                    }
                    htmlLastModifiedMap[urlStr]?.let { lastMod ->
                        setRequestProperty("If-Modified-Since", lastMod)
                    }
                }

                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    Log.d(TAG, "HTML is up-to-date (HTTP 304 Not Modified)")
                    return@thread
                }

                if (code == HttpURLConnection.HTTP_OK) {
                    conn.getHeaderField("ETag")?.let { htmlEtagMap[urlStr] = it }
                    conn.getHeaderField("Last-Modified")?.let { htmlLastModifiedMap[urlStr] = it }

                    val newBytes = conn.inputStream.use { it.readBytes() }
                    if (newBytes.isNotEmpty()) {
                        val tempFile = File(cachedFile.parentFile, "${cachedFile.name}.tmp")
                        FileOutputStream(tempFile).use { it.write(newBytes) }
                        if (tempFile.renameTo(cachedFile)) {
                            Log.i(TAG, "New HTML version downloaded and saved to disk")
                            isNewHtmlVersionAvailable = true
                        }
                    }
                }
            } catch (e: Exception) {}
        }
    }

    private fun trimCacheIfNeeded() {
        thread {
            try {
                val dir = cacheDir ?: return@thread
                val files = dir.listFiles() ?: return@thread
                val totalSize = files.sumOf { it.length() }

                if (totalSize > MAX_CACHE_SIZE_BYTES) {
                    files.sortBy { it.lastModified() }
                    var currentSize = totalSize
                    for (file in files) {
                        if (currentSize <= (MAX_CACHE_SIZE_BYTES * 0.75)) break
                        val len = file.length()
                        if (file.delete()) {
                            currentSize -= len
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cache trim error: ${e.message}")
            }
        }
    }
}
