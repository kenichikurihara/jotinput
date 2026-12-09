package com.example.myasr.context.provisioning.infrastructure

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Shared HTTPS-only HTTP connection opener and bounded stream reader for all
 * on-device model and dictionary provisioning downloaders.
 *
 * Refuses `http://` initial URLs and any `http://` redirect targets (`Location`),
 * and limits downloaded/decompressed byte counts against zip/gzip bomb or truncated DoS attacks.
 */
object HttpsDownloadGuard {

    data class OpenedHttpsConnection(
        val connection: HttpURLConnection,
        val responseCode: Int,
        val finalUrl: String
    )

    class BoundedInputStream(
        delegate: InputStream,
        private val maxBytes: Long,
        private val label: String
    ) : FilterInputStream(delegate) {
        private var bytesRead: Long = 0L

        override fun read(): Int {
            val b = super.read()
            if (b != -1) {
                bytesRead++
                if (bytesRead > maxBytes) {
                    throw IOException("$label exceeded maximum allowed size ($maxBytes bytes)")
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val read = super.read(b, off, len)
            if (read > 0) {
                bytesRead += read
                if (bytesRead > maxBytes) {
                    throw IOException("$label exceeded maximum allowed size ($maxBytes bytes)")
                }
            }
            return read
        }
    }

    internal fun resolveAndValidateHttpsRedirect(currentUrl: String, location: String?): String {
        val trimmed = location?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            throw IOException("Redirect without Location header")
        }
        val baseUrl = URL(currentUrl)
        val resolvedUrl = URL(baseUrl, trimmed)
        if (!resolvedUrl.protocol.equals("https", ignoreCase = true)) {
            throw IOException("Refusing non-HTTPS redirect target: ${resolvedUrl.protocol}://${resolvedUrl.host}")
        }
        return resolvedUrl.toString()
    }

    fun openHttpsConnection(
        initialUrl: String,
        method: String = "GET",
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 60_000,
        maxRedirects: Int = 5,
        headers: Map<String, String> = emptyMap(),
        checkActive: () -> Unit = {}
    ): OpenedHttpsConnection {
        var currentUrl = initialUrl
        var redirectCount = 0
        while (true) {
            checkActive()
            val parsedUrl = URL(currentUrl)
            if (!parsedUrl.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Refusing non-HTTPS URL: ${parsedUrl.protocol}://${parsedUrl.host}")
            }
            val conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = method
                setRequestProperty("User-Agent", "JotInput-Android/1.0")
                for ((k, v) in headers) {
                    setRequestProperty(k, v)
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (redirectCount >= maxRedirects) {
                    throw IOException("Too many HTTP redirects (> $maxRedirects) for $initialUrl")
                }
                currentUrl = resolveAndValidateHttpsRedirect(currentUrl, location)
                redirectCount++
                continue
            }
            return OpenedHttpsConnection(
                connection = conn,
                responseCode = code,
                finalUrl = currentUrl
            )
        }
    }
}
