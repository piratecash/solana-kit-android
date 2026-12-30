package io.horizontalsystems.solanakit.network

import com.solana.networking.HttpNetworkingRouter
import com.solana.networking.HttpRpcResponse
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** Posts one signed transaction to any number of nodes and counts the POSTs after which a node may hold it. */
internal class BroadcastAttempts {
    private val unresolved = AtomicInteger()

    val count: Int get() = unresolved.get()

    fun onNotTaken() {
        unresolved.decrementAndGet()
    }

    /** Throws on transport failure; cancelling the caller cancels the request. */
    suspend fun post(url: URL, body: String): HttpRpcResponse = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder()
            .url(url)
            .post(OneShotJson(body))
            .tag(BroadcastAttempts::class.java, this)
            .build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            // OkHttp swallows what this throws, and reading the body can throw.
            override fun onResponse(call: Call, response: Response) =
                continuation.resumeWith(runCatching { response.use(::toRpcResponse) })
        })
    }

    private fun toRpcResponse(response: Response) = HttpRpcResponse(
        status = response.code,
        body = response.body.string(),
        retryAfter = response.header(HttpNetworkingRouter.RETRY_AFTER_HEADER)?.toLongOrNull(),
    )

    /** One-shot, so OkHttp never repeats the POST by itself. */
    private class OneShotJson(json: String) : RequestBody() {
        private val bytes = json.encodeToByteArray()

        override fun contentType(): MediaType = "application/json; charset=utf-8".toMediaType()
        override fun contentLength(): Long = bytes.size.toLong()
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    /** A network interceptor runs only on an established connection, so DNS and connect failures are not counted. */
    private object Counter : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val attempts = chain.request().tag(BroadcastAttempts::class.java)
            attempts?.unresolved?.incrementAndGet()
            val response = chain.proceed(chain.request())
            if (response.code == HTTP_TOO_MANY_REQUESTS) attempts?.onNotTaken()
            return response
        }
    }

    private companion object {
        // Giving up on a slow answer earlier would send the transaction on to the next node.
        val TIMEOUT = 60.seconds.toJavaDuration()

        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT)
            .readTimeout(TIMEOUT)
            .addNetworkInterceptor(Counter)
            .build()
    }
}
