package com.thoxy.teluma.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.thoxy.teluma.util.Http
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection

/**
 * The player's HTTP: playlists and manifests (the loads ExoPlayer marks FLAG_ALLOW_GZIP: HLS playlists, DASH
 * manifests) go through Teluma's own HTTP, which asks for zstd, br, gzip or deflate and decodes the answer;
 * ExoPlayer's own HTTP would only ask for gzip. Everything else (video and audio segments, keys, ranges) goes to
 * [upstream] as it is, which asks for no compression ("identity"): of no use on media, and some servers get it wrong.
 */
@OptIn(UnstableApi::class)
class CompressedDataSource(private val upstream: HttpDataSource, private val ua: () -> String, private val seal: () -> Boolean = { false }) : DataSource {
    /** [seal]: what plays is an archive (catch-up): its HLS playlists get their end mark ([HlsSeal]) */
    class Factory(private val upstream: HttpDataSource.Factory, private val ua: () -> String, private val seal: () -> Boolean = { false }) : DataSource.Factory {
        override fun createDataSource(): DataSource = CompressedDataSource(upstream.createDataSource(), ua, seal)
    }

    private val listeners = ArrayList<TransferListener>()
    private var conn: HttpURLConnection? = null
    private var body: InputStream? = null
    private var spec: DataSpec? = null
    private var own = false
    private var url: Uri? = null

    override fun addTransferListener(l: TransferListener) {
        listeners += l
        upstream.addTransferListener(l)
    }

    override fun open(dataSpec: DataSpec): Long {
        val scheme = dataSpec.uri.scheme?.lowercase()
        own = dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP) && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET &&
            dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong() && (scheme == "http" || scheme == "https")
        if (!own) return upstream.open(dataSpec)
        spec = dataSpec
        for (l in listeners) l.onTransferInitializing(this, dataSpec, true)
        val c = try {
            Http.open(dataSpec.uri.toString(), 20_000, mapOf("User-Agent" to ua()) + dataSpec.httpRequestHeaders)
        } catch (e: Http.Status) {
            throw HttpDataSource.InvalidResponseCodeException(e.code, null, e, emptyMap(), dataSpec, ByteArray(0))
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
        conn = c
        // the address after redirects: relative segment addresses are resolved against it
        url = Uri.parse(c.url.toString())
        body = try { Http.body(c).let { if (seal()) sealed(it) else it } } catch (e: IOException) {
            c.disconnect(); conn = null
            throw HttpDataSource.HttpDataSourceException(e, dataSpec, PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
        for (l in listeners) l.onTransferStart(this, dataSpec, true)
        // decoded, the length is not known in advance
        return C.LENGTH_UNSET.toLong()
    }

    /** the whole playlist, end mark added when the archive lacks it (a playlist that is too big is left as it is) */
    private fun sealed(input: InputStream): InputStream {
        val b = java.io.BufferedInputStream(input, 64 * 1024)
        b.mark(HlsSeal.MAX_BYTES + 1)
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = b.read(buf); if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > HlsSeal.MAX_BYTES) { b.reset(); return b }
        }
        b.close()
        return java.io.ByteArrayInputStream(HlsSeal.seal(out.toByteArray()))
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!own) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        val n = try { body!!.read(buffer, offset, length) } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException(e, spec!!, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, HttpDataSource.HttpDataSourceException.TYPE_READ)
        }
        if (n < 0) return C.RESULT_END_OF_INPUT
        for (l in listeners) l.onBytesTransferred(this, spec!!, true, n)
        return n
    }

    override fun getUri(): Uri? = if (own) url else upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (own) conn?.headerFields?.filterKeys { it != null }.orEmpty() else upstream.responseHeaders

    override fun close() {
        if (!own) { upstream.close(); return }
        val s = spec
        try { body?.close() } catch (_: IOException) {} finally {
            conn?.disconnect()
            body = null; conn = null; spec = null; own = false
            if (s != null) for (l in listeners) l.onTransferEnd(this, s, true)
        }
    }
}
