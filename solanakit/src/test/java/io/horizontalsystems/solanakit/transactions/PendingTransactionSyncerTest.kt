package io.horizontalsystems.solanakit.transactions

import com.solana.api.Api
import com.solana.api.Meta
import com.solana.networking.HttpRpcResponse
import com.solana.networking.RpcError
import com.solana.networking.RpcRequest
import com.solana.networking.RpcResponse
import com.solana.networking.decodeRpcResponse
import com.solana.networking.postJsonRpc
import io.horizontalsystems.solanakit.database.transaction.TransactionStorage
import io.horizontalsystems.solanakit.models.FullTransaction
import io.horizontalsystems.solanakit.models.Transaction
import io.horizontalsystems.solanakit.network.FailoverRpcRouter
import io.horizontalsystems.solanakit.network.RpcOutcome
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URL

@OptIn(ExperimentalCoroutinesApi::class)
class PendingTransactionSyncerTest {

    private val router = mockk<FailoverRpcRouter>()
    private val storage = mockk<TransactionStorage>(relaxed = true)
    private val transactionManager = mockk<TransactionManager>(relaxed = true)

    private val updated = mutableListOf<Transaction>()
    private val deleted = mutableListOf<String>()
    private val published = mutableListOf<String>()
    private val sentBodies = mutableListOf<String>()
    private val statusRequests = mutableListOf<String>()

    private val syncer = PendingTransactionSyncer(Api(router), storage, transactionManager, router, null)

    @Before
    fun setUp() {
        mockkStatic(NETWORKING_ROUTER_KT)
        coEvery { postJsonRpc(any(), any()) } answers {
            sentBodies += secondArg<String>()
            HttpRpcResponse(200, "{}", null)
        }
        coEvery { router.withDirectUrl<Any>("sendTransaction", any()) } coAnswers {
            secondArg<suspend (URL) -> Any>().invoke(URL("https://rpc.example"))
        }
        publicNodeAnswers(statuses("null"))
        coEvery { storage.updateTransactions(any()) } answers { updated += firstArg<List<Transaction>>() }
        coEvery { storage.deleteExternalTransactions(any()) } answers { deleted += firstArg<List<String>>() }
        coEvery { storage.getFullTransactions(any<List<String>>()) } answers {
            firstArg<List<String>>().map { FullTransaction(transaction(hash = it), emptyList()) }
        }
        every { transactionManager.notifyTransactionsUpdate(any()) } answers {
            published += firstArg<List<FullTransaction>>().map { it.transaction.hash }
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(NETWORKING_ROUTER_KT)
    }

    @Test
    fun sync_notFoundBeforeExpiry_sendsSameBytesAgainAndStaysPending() = runTest {
        pending(transaction(), blockHeight = LAST_VALID) { RpcResponse(result = null) }

        syncer.sync()

        assertTrue(sentBodies.single().contains("\"$SIGNED_BYTES\""))
        assertUntouched()
    }

    @Test
    fun sync_notFoundJustAfterExpiry_waitsWithoutSending() = runTest {
        pending(transaction(), blockHeight = LAST_VALID + 150) { RpcResponse(result = null) }

        syncer.sync()

        assertTrue(sentBodies.isEmpty())
        assertUntouched()
    }

    @Test
    fun sync_notFoundLongAfterExpiry_marksFailedAndPublishes() = runTest {
        pending(transaction(), blockHeight = LAST_VALID + 151) { RpcResponse(result = null) }

        syncer.sync()

        assertEquals(listOf(transaction().copy(pending = false, error = "BlockHash expired")), updated)
        assertEquals(listOf(HASH), published)
        assertTrue(sentBodies.isEmpty())
    }

    @Test
    fun sync_expiredButSignatureLanded_isConfirmedWithTheChainError() = runTest {
        pending(transaction(), blockHeight = LONG_EXPIRED) { RpcResponse(result = null) }
        for ((err, expected) in listOf("null" to null, "\"ProgramAccountNotFound\"" to "\"ProgramAccountNotFound\"")) {
            updated.clear()
            publicNodeAnswers(statuses("""{"slot":1,"confirmations":null,"err":$err,"confirmationStatus":"finalized"}"""))

            syncer.sync()

            assertEquals(listOf(transaction().copy(pending = false, error = expected)), updated)
        }
        assertEquals(listOf(HASH, HASH), published)
        assertTrue(statusRequests.all { it.contains(HASH) && it.contains("\"searchTransactionHistory\":true") })
    }

    @Test
    fun sync_expiredButNoUsableStatusAnswer_staysPending() = runTest {
        pending(transaction(), blockHeight = LONG_EXPIRED) { RpcResponse(result = null) }
        publicNodeAnswers("{}")
        syncer.sync()
        coEvery { router.execute<Any?>(any(), any(), publicOnly = true) } returns
                RpcOutcome.HttpFailure(status = 429, retryAfter = null, body = "")
        syncer.sync()

        assertUntouched()
    }

    @Test
    fun sync_nodeErrorAfterExpiry_staysPending() = runTest {
        pending(transaction(), blockHeight = LONG_EXPIRED) { RpcResponse(error = RpcError(-32005, "Node is behind")) }

        syncer.sync()

        assertUntouched()
    }

    @Test
    fun sync_lookupTimesOutAfterExpiry_staysPending() = runTest {
        pending(transaction(), blockHeight = LONG_EXPIRED) { awaitCancellation() }

        syncer.sync()

        assertUntouched()
    }

    @Test
    fun sync_resendNeverAnswers_isAbandonedAndNextTransactionIsProcessed() = runTest {
        coEvery { postJsonRpc(any(), any()) } coAnswers { awaitCancellation() }
        val expired = transaction(hash = "expired").copy(lastValidBlockHeight = 0)
        pending(transaction(), expired, blockHeight = LAST_VALID) { RpcResponse(result = null) }

        syncer.sync()

        assertEquals(listOf("expired"), updated.map { it.hash })
        assertEquals(listOf("expired"), published)
    }

    @Test
    fun sync_cancelledDuringLookup_changesNothingAndStops() = runTest {
        var lookups = 0
        pending(transaction(), transaction(hash = "second"), blockHeight = LONG_EXPIRED) {
            lookups++
            awaitCancellation()
        }
        var finishedNormally = false
        val job = launch {
            syncer.sync()
            finishedNormally = true
        }
        runCurrent()
        assertEquals(1, lookups)

        job.cancel()
        job.join()

        assertEquals(false, finishedNormally)
        assertUntouched()
    }

    @Test
    fun sync_foundOnChain_isConfirmedWithTheChainError() = runTest {
        val meta = mockk<Meta> { every { err } returns JsonPrimitive("InstructionError") }
        val onChain = TransactionResult(blockTime = 1, meta = meta, slot = 1, transaction = null)
        pending(transaction(), blockHeight = LONG_EXPIRED) { RpcResponse(result = onChain) }

        syncer.sync()

        assertEquals(listOf(transaction().copy(pending = false, error = "\"InstructionError\"")), updated)
        assertEquals(listOf(HASH), published)
    }

    @Test
    fun sync_externalExpired_isDeletedAndNotPublished() = runTest {
        pending(transaction(external = true), blockHeight = LONG_EXPIRED) { RpcResponse(result = null) }

        syncer.sync()

        assertEquals(listOf(HASH), deleted)
        assertTrue(updated.isEmpty())
        assertTrue(published.isEmpty())
    }

    private fun pending(
        vararg transactions: Transaction,
        blockHeight: Long,
        lookup: suspend () -> RpcResponse<Any?>,
    ) {
        coEvery { storage.pendingTransactions() } returns transactions.toList()
        coEvery { router.makeRequest<Any?>(any(), any()) } coAnswers {
            when (firstArg<RpcRequest>().method) {
                "getBlockHeight" -> RpcResponse(result = blockHeight)
                else -> lookup()
            }
        }
    }

    private fun publicNodeAnswers(body: String) {
        coEvery { router.execute<Any?>(any(), any(), publicOnly = true) } answers {
            statusRequests += firstArg<RpcRequest>().params.toString()
            RpcOutcome.Success(decodeRpcResponse(body, secondArg<KSerializer<Any?>>(), null).result)
        }
    }

    private fun statuses(status: String) = """{"jsonrpc":"2.0","result":{"context":{"slot":1},"value":[$status]},"id":"1"}"""

    private fun assertUntouched() {
        assertTrue(updated.isEmpty())
        assertTrue(deleted.isEmpty())
        assertTrue(published.isEmpty())
    }

    private fun transaction(hash: String = HASH, external: Boolean = false) = Transaction(
        hash = hash,
        timestamp = 1,
        lastValidBlockHeight = LAST_VALID,
        base64Encoded = SIGNED_BYTES,
        external = external,
    )

    private companion object {
        const val NETWORKING_ROUTER_KT = "com.solana.networking.NetworkingRouterKt"
        const val HASH = "hash"
        const val SIGNED_BYTES = "c2lnbmVk"
        const val LAST_VALID = 1_000L
        const val LONG_EXPIRED = LAST_VALID + 10_000
    }
}
