package io.horizontalsystems.solanakit.transactions

import com.solana.networking.HttpRpcResponse
import com.solana.networking.Network
import com.solana.networking.RPCEndpoint
import com.solana.networking.postJsonRpc
import io.horizontalsystems.solanakit.SolanaKit
import io.horizontalsystems.solanakit.network.AlchemyEndpoint
import io.horizontalsystems.solanakit.network.ApiKeyRotation
import io.horizontalsystems.solanakit.network.FailoverRpcRouter
import io.horizontalsystems.solanakit.network.FirstIndexRandom
import io.horizontalsystems.solanakit.network.PublicPacer
import io.mockk.coEvery
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.sol4k.exception.RpcException
import java.net.ConnectException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/** Real HTTP on virtual time: a lookup blocks the test thread, so no virtual second passes while it runs. */
@OptIn(ExperimentalCoroutinesApi::class)
class TransactionBroadcasterTest {

    private val server = MockWebServer()
    private val answers = ConcurrentHashMap<String, MockResponse>()
    private val posts = CopyOnWriteArrayList<String>()
    private val lookups = CopyOnWriteArrayList<String>()
    private var onLookup: (attempt: Int) -> MockResponse = { status("null") }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val node = request.path.orEmpty().substringAfterLast('/')
                val body = request.body.readUtf8()
                if (body.contains("\"getSignatureStatuses\"")) {
                    lookups += body
                    return onLookup(lookups.size)
                }
                posts += node
                return answers.getValue(node)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        unmockkStatic(NETWORKING_ROUTER_KT)
        server.shutdown()
    }

    @Test
    fun send_accepted_returnsSignatureWithoutLookup() = runTest {
        answers[PUBLIC] = accepted()

        assertEquals(SIGNATURE, broadcaster().send(SIGNED, SIGNATURE))
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun send_nothingLeftTheDevice_throwsOriginalErrorAtOnce() = runTest {
        val error = failureOf { broadcaster(publicUrl = deadUrl()).send(SIGNED, SIGNATURE) }

        assertEquals(Error::class.java, error.javaClass)
        assertTrue(error.message.orEmpty().contains("Failed to connect"))
        assertEquals(0L, currentTime)
    }

    @Test
    fun sendDirect_nothingLeftTheDevice_throwsOriginalErrorAtOnce() = runTest {
        val error = failureOf { broadcaster(publicUrl = deadUrl()).sendDirect(SIGNED, SIGNATURE) }

        assertTrue(error is ConnectException)
        assertEquals(0L, currentTime)
    }

    @Test
    fun send_answerLostAndNeverFound_throwsUnconfirmedAfterLookupWindow() = runTest {
        answers[PUBLIC] = lostAnswer()

        val error = failureOf { broadcaster().send(SIGNED, SIGNATURE) } as SolanaKit.BroadcastUnconfirmed

        assertEquals(SIGNATURE, error.signature)
        assertEquals(Error::class.java, error.cause?.javaClass)
        assertEquals(15_000L, currentTime)
        assertEquals(listOf(PUBLIC), posts)
        assertTrue(lookups.all { it.contains(SIGNATURE) && it.contains("\"searchTransactionHistory\":true") })
    }

    @Test
    fun send_answerLostFoundOnThirdLookup_returnsSignature() = runTest {
        answers[PUBLIC] = lostAnswer()
        onLookup = { attempt -> status(if (attempt == 3) LANDED else "null") }

        assertEquals(SIGNATURE, broadcaster().send(SIGNED, SIGNATURE))
        assertEquals(3, lookups.size)
    }

    @Test
    fun send_answerLostFoundWithChainError_returnsSignature() = runTest {
        answers[PUBLIC] = lostAnswer()
        onLookup = { status("""{"slot":1,"confirmations":null,"err":{"InstructionError":[0,"Custom"]}}""") }

        assertEquals(SIGNATURE, broadcaster().send(SIGNED, SIGNATURE))
    }

    @Test
    fun send_answerLostAndLookupsFail_throwsUnconfirmed() = runTest {
        answers[PUBLIC] = lostAnswer()
        onLookup = { MockResponse().setResponseCode(500) }

        assertTrue(failureOf { broadcaster().send(SIGNED, SIGNATURE) } is SolanaKit.BroadcastUnconfirmed)
    }

    @Test
    fun send_answerWithoutResult_throwsUnconfirmed() = runTest {
        answers[PUBLIC] = MockResponse().setBody("{}")

        assertTrue(failureOf { broadcaster().send(SIGNED, SIGNATURE) } is SolanaKit.BroadcastUnconfirmed)
    }

    @Test
    fun send_refusedAndNotFound_throwsOriginalErrorAfterOneLookup() = runTest {
        listOf(-32002, -32003).forEachIndexed { index, code ->
            answers[PUBLIC] = nodeError(code, "refused $code")

            val error = failureOf { broadcaster().send(SIGNED, SIGNATURE) }

            assertEquals(Error::class.java, error.javaClass)
            assertEquals("refused $code", error.message)
            assertEquals(index + 1, lookups.size)
        }
    }

    @Test
    fun send_refusedButFound_returnsSignature() = runTest {
        answers[PUBLIC] = nodeError(-32002, "Transaction simulation failed")
        onLookup = { status(LANDED) }

        assertEquals(SIGNATURE, broadcaster().send(SIGNED, SIGNATURE))
    }

    @Test
    fun send_unlistedNodeError_throwsUnconfirmed() = runTest {
        answers[PUBLIC] = nodeError(-32603, "Internal error")

        assertTrue(failureOf { broadcaster().send(SIGNED, SIGNATURE) } is SolanaKit.BroadcastUnconfirmed)
    }

    @Test
    fun send_keyedAnswerLostThenRefusedAndNotFound_throwsUnconfirmed() = runTest {
        answers[KEY_A] = lostAnswer()
        answers[PUBLIC] = nodeError(-32002, "Blockhash not found")

        val error = failureOf { broadcaster(KEY_A).send(SIGNED, SIGNATURE) } as SolanaKit.BroadcastUnconfirmed

        assertEquals("Blockhash not found", error.cause?.message)
        assertEquals(listOf(KEY_A, PUBLIC), posts)
    }

    @Test
    fun send_keyedAnswerLostThenRefusedForRateLimit_throwsUnconfirmed() = runTest {
        answers[KEY_A] = lostAnswer()
        answers[PUBLIC] = nodeError(-32002, "Request capacity exceeded")

        assertTrue(failureOf { broadcaster(KEY_A).send(SIGNED, SIGNATURE) } is SolanaKit.BroadcastUnconfirmed)
    }

    @Test
    fun send_keyedAnswerLostThenAlreadyProcessed_returnsSignatureWithoutLookup() = runTest {
        answers[KEY_A] = lostAnswer()
        answers[PUBLIC] = nodeError(-32002, "This transaction has already been processed")

        assertEquals(SIGNATURE, broadcaster(KEY_A).send(SIGNED, SIGNATURE))
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun send_everyNodeRateLimits_throwsOriginalErrorWithoutLookup() = runTest {
        answers[KEY_A] = nodeError(-32005, "compute units capacity exceeded")
        answers[PUBLIC] = MockResponse().setResponseCode(429).setBody("Too many requests")

        val error = failureOf { broadcaster(KEY_A).send(SIGNED, SIGNATURE) }

        assertEquals(Error::class.java, error.javaClass)
        assertEquals("Too many requests", error.message)
        assertEquals(listOf(KEY_A, PUBLIC), posts)
        assertTrue(lookups.isEmpty())
    }

    @Test
    fun send_keysRateLimitThenRefused_throwsOriginalError() = runTest {
        answers[KEY_A] = MockResponse().setResponseCode(429)
        answers[KEY_B] = nodeError(-32005, "compute units capacity exceeded")
        answers[PUBLIC] = nodeError(-32002, "Transaction simulation failed")

        val error = failureOf { broadcaster(KEY_A, KEY_B).send(SIGNED, SIGNATURE) }

        assertEquals(Error::class.java, error.javaClass)
        assertEquals("Transaction simulation failed", error.message)
        assertEquals(1, lookups.size)
    }

    @Test
    fun send_unavailableWithRetryAfterZero_postsOnce() = runTest {
        answers[PUBLIC] = MockResponse().setResponseCode(503).setHeader("Retry-After", "0")

        failureOf { broadcaster().send(SIGNED, SIGNATURE) }

        assertEquals(listOf(PUBLIC), posts)
    }

    @Test
    fun send_lookupBlocksItsThread_throwsUnconfirmedInTimeAndCancelsOnAnotherThread() = runTest {
        answers[PUBLIC] = lostAnswer()
        val endedOrBlocked = Semaphore(0)
        val neverAnswered = CountDownLatch(1)
        val cancelledOn = CopyOnWriteArrayList<Thread>()
        // Waits for the task to end or block, so virtual time cannot outrun a lookup that is still starting.
        val threads = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                thread(isDaemon = true) {
                    block.run()
                    endedOrBlocked.release()
                }
                endedOrBlocked.acquire()
            }
        }
        mockkStatic(NETWORKING_ROUTER_KT)
        coEvery { postJsonRpc(any(), any()) } coAnswers {
            suspendCancellableCoroutine<HttpRpcResponse> { continuation ->
                continuation.invokeOnCancellation { cancelledOn += Thread.currentThread() }
                endedOrBlocked.release()
                neverAnswered.await()
            }
        }

        val error = failureOf { broadcaster(lookupDispatcher = threads).send(SIGNED, SIGNATURE) }
        neverAnswered.countDown()

        assertTrue(error is SolanaKit.BroadcastUnconfirmed)
        assertEquals(15_000L, currentTime)
        assertTrue(cancelledOn.isNotEmpty())
        assertFalse(Thread.currentThread() in cancelledOn)
    }

    @Test
    fun send_refusedAndLookupHangs_throwsRefusalAfterItsLimit() = runTest {
        answers[PUBLIC] = nodeError(-32002, "Blockhash not found")
        mockkStatic(NETWORKING_ROUTER_KT)
        coEvery { postJsonRpc(any(), any()) } coAnswers { awaitCancellation() }

        val error = failureOf { broadcaster().send(SIGNED, SIGNATURE) }

        assertEquals("Blockhash not found", error.message)
        assertEquals(5_000L, currentTime)
    }

    @Test
    fun send_cancelledDuringLookup_rethrowsCancellation() = runTest {
        val lookupStarted = CompletableDeferred<Unit>()
        answers[PUBLIC] = lostAnswer()
        onLookup = {
            lookupStarted.complete(Unit)
            status("null")
        }
        var error: Throwable? = null
        val sending = launch { error = failureOf { broadcaster().send(SIGNED, SIGNATURE) } }

        lookupStarted.await()
        sending.cancelAndJoin()

        assertTrue(error is CancellationException)
    }

    @Test
    fun send_keysFail_walksEveryKeyThenPublic() = runTest {
        answers[KEY_A] = lostAnswer()
        answers[KEY_B] = MockResponse().setResponseCode(500)
        answers[PUBLIC] = accepted()

        assertEquals(SIGNATURE, broadcaster(KEY_A, KEY_B).send(SIGNED, SIGNATURE))
        assertEquals(listOf(KEY_A, KEY_B, PUBLIC), posts)
    }

    @Test
    fun sendDirect_keyFails_walksOneKeyThenPublic() = runTest {
        val keyedFailures =
            listOf(
                lostAnswer(),
                MockResponse().setResponseCode(500),
                MockResponse().setBody("{}"),
                nodeError(-32005, "Node is behind"),
            )
        keyedFailures.forEach { keyed ->
            posts.clear()
            answers[KEY_A] = keyed
            answers[PUBLIC] = accepted()

            assertEquals(SIGNATURE, broadcaster(KEY_A, KEY_B).sendDirect(SIGNED, SIGNATURE))
            assertEquals(listOf(KEY_A, PUBLIC), posts)
        }
    }

    @Test
    fun sendDirect_keyedRefusalAndNotFound_throwsOriginalErrorWithoutPublicPost() = runTest {
        answers[KEY_A] = nodeError(-32002, "Slippage exceeded")

        val error = failureOf { broadcaster(KEY_A).sendDirect(SIGNED, SIGNATURE) } as RpcException

        assertEquals(-32002, error.code)
        assertEquals("Slippage exceeded", error.message)
        assertEquals(listOf(KEY_A), posts)
        assertEquals(1, lookups.size)
    }

    @Test
    fun sendDirect_answerLostAndNeverFound_throwsUnconfirmed() = runTest {
        answers[PUBLIC] = lostAnswer()

        val error = failureOf { broadcaster().sendDirect(SIGNED, SIGNATURE) } as SolanaKit.BroadcastUnconfirmed

        assertEquals(SIGNATURE, error.signature)
    }

    @Test
    fun sendDirect_keyedRefusalEchoesKey_redactsKeyAndKeepsItHealthy() = runTest {
        val keys = rotation(KEY_A)
        answers[KEY_A] = nodeError(-32002, "Refused for $KEY_A")

        val error = failureOf { broadcaster(keys).sendDirect(SIGNED, SIGNATURE) }

        assertFalse(error.toString(), error.toString().contains(KEY_A))
        assertTrue(keys.hasHealthyKey())
    }

    @Test
    fun send_keyedAnswerLost_bansKey() = runTest {
        val keys = rotation(KEY_A)
        answers[KEY_A] = lostAnswer()
        answers[PUBLIC] = accepted()

        broadcaster(keys).send(SIGNED, SIGNATURE)

        assertFalse(keys.hasHealthyKey())
    }

    private fun TestScope.broadcaster(
        vararg keys: String,
        publicUrl: URL = server.url("/$PUBLIC").toUrl(),
        lookupDispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ) = broadcaster(rotation(*keys), publicUrl, lookupDispatcher)

    private fun TestScope.broadcaster(
        keys: ApiKeyRotation,
        publicUrl: URL = server.url("/$PUBLIC").toUrl(),
        lookupDispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ) = TransactionBroadcaster(
        FailoverRpcRouter(
            publicEndpoint = RPCEndpoint.custom(publicUrl, publicUrl, Network.mainnetBeta),
            keys = keys,
            alchemy = AlchemyEndpoint(server.url("/v2/").toString()),
            pacer = PublicPacer(testScheduler.timeSource),
            networkErrorListener = null,
        ),
        lookupDispatcher,
    )

    private fun TestScope.rotation(vararg keys: String) =
        ApiKeyRotation(keys.toList(), FirstIndexRandom, testScheduler.timeSource)

    private fun deadUrl(): URL = MockWebServer().run {
        start()
        url("/$PUBLIC").toUrl().also { shutdown() }
    }

    private suspend fun failureOf(block: suspend () -> Unit): Throwable = try {
        block()
        throw AssertionError("No failure")
    } catch (error: Throwable) {
        error
    }

    private fun accepted() = MockResponse().setBody("""{"jsonrpc":"2.0","result":"$SIGNATURE","id":"1"}""")

    private fun lostAnswer() = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    private fun nodeError(code: Int, message: String) =
        MockResponse().setBody("""{"jsonrpc":"2.0","error":{"code":$code,"message":"$message"},"id":"1"}""")

    private fun status(status: String) =
        MockResponse().setBody("""{"jsonrpc":"2.0","result":{"context":{"slot":1},"value":[$status]},"id":"1"}""")

    private companion object {
        const val NETWORKING_ROUTER_KT = "com.solana.networking.NetworkingRouterKt"
        const val PUBLIC = "public"
        const val KEY_A = "keyA"
        const val KEY_B = "keyB"
        const val SIGNED = "c2lnbmVk"
        const val SIGNATURE = "5VERv8NMvzbJMEkV8xnrLkEaWRtSz9CosKDYjCJjBRnbJLgp8uirBgmQpjKhoR4tjF3ZpRzrFmBV6UjKdiSZkQUW"
        const val LANDED = """{"slot":1,"confirmations":1,"err":null,"confirmationStatus":"confirmed"}"""
    }
}
