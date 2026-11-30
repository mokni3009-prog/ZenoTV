package com.zenotv.app.player

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * ResponseDeadlineDataSource (T-01, Worker E): a 4 s deadline on
 * every HTTP hop's headers.
 *
 * Media3's `open()` is the headers hop (manifest, segment): it
 * runs on a shared worker thread and must return within
 * [RESPONSE_DEADLINE_MS], or the delegate is closed and an
 * `IOException("ResponseDeadline")` is thrown. Body reads after a
 * successful `open()` keep the long read timeout (T-20) — a slow
 * TS body that legitimately stalls and resumes is not cut.
 *
 * The ExoEngine recognises the "ResponseDeadline" cause in its
 * error path and reports it to the coordinator (T-29: two
 * consecutive deadline misses -> rejoin via the panel).
 */
class ResponseDeadlineDataSource(
    private val delegate: DataSource
) : DataSource {

    companion object {
        /** Headers deadline per hop, milliseconds. */
        const val RESPONSE_DEADLINE_MS = 4_000L

        /** Shared worker pool for deadline-guarded opens. */
        private val executor = Executors.newCachedThreadPool { r ->
            Thread(r, "zeno-response-deadline").apply { isDaemon = true }
        }

        /** True when [t] (or any cause in its chain) is a deadline miss. */
        fun isDeadlineMiss(t: Throwable?): Boolean {
            var cur = t
            while (cur != null) {
                if (cur is IOException && cur.message == "ResponseDeadline") return true
                cur = cur.cause
            }
            return false
        }
    }

    override fun open(dataSpec: DataSpec): Long {
        val future = executor.submit<Long> { delegate.open(dataSpec) }
        return try {
            future.get(RESPONSE_DEADLINE_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            try {
                delegate.close()
            } catch (_: Exception) {
            }
            throw IOException("ResponseDeadline")
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is IOException) throw cause
            if (cause is RuntimeException) throw cause
            throw IOException(cause)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("ResponseDeadline", e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        delegate.read(buffer, offset, length)

    override fun close() = delegate.close()

    override fun getUri(): Uri? = delegate.uri

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate.responseHeaders

    /** Factory wrapper: every data source it creates is deadline-guarded. */
    class Factory(private val delegate: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ResponseDeadlineDataSource(delegate.createDataSource())
    }
}
