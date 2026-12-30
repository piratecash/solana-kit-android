package io.horizontalsystems.solanakit

import com.solana.actions.Action
import com.solana.api.Api
import com.solana.core.HotAccount
import com.solana.networking.Network
import com.solana.networking.RPCEndpoint
import io.horizontalsystems.solanakit.core.SyncManager
import io.horizontalsystems.solanakit.database.transaction.TransactionStorage
import io.horizontalsystems.solanakit.models.Address
import io.horizontalsystems.solanakit.network.AlchemyEndpoint
import io.horizontalsystems.solanakit.network.ApiKeyRotation
import io.horizontalsystems.solanakit.network.FailoverRpcRouter
import io.horizontalsystems.solanakit.network.PublicPacer
import io.horizontalsystems.solanakit.transactions.TransactionManager
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.sol4k.Base58
import org.sol4k.PublicKey
import org.sol4k.TransactionMessage
import org.sol4k.instruction.TransferInstruction

@OptIn(ExperimentalCoroutinesApi::class)
class SolanaKitSendTest {

    private val server = MockWebServer()
    private val storage = mockk<TransactionStorage>(relaxed = true)
    private val account = HotAccount()
    private val recipient = HotAccount().publicKey.toBase58()
    private var sendAnswer = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                return when {
                    body.contains("getLatestBlockhash") ->
                        result("""{"blockhash":"$BLOCKHASH","lastValidBlockHeight":9}""")
                    body.contains("getSignatureStatuses") -> result("[null]")
                    else -> sendAnswer
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun sendSol_answerLostAndNotFound_throwsUnconfirmedAndStoresNothing() = runTest {
        val unconfirmed = unconfirmedOf { kit().sendSol(Address(recipient), 1_000, Signer(account)) }

        assertEquals(64, Base58.decode(unconfirmed.signature).size)
        coVerify(exactly = 0) { storage.addTransactions(any()) }
    }

    @Test
    fun sendRawTransaction_answerLostAndNotFound_throwsUnconfirmedWithTransactionSignature() = runTest {
        val message = transferMessage()

        val unconfirmed = unconfirmedOf { kit().sendRawTransaction(unsigned(message), Signer(account)) }

        assertEquals(Base58.encode(account.sign(message)), unconfirmed.signature)
    }

    @Test
    fun sendRawTransaction_accepted_returnsPendingTransaction() = runTest {
        sendAnswer = MockResponse().setBody("""{"jsonrpc":"2.0","result":"accepted","id":"1"}""")
        val message = transferMessage()

        val transaction = kit().sendRawTransaction(unsigned(message), Signer(account)).transaction

        assertEquals(Base58.encode(account.sign(message)), transaction.hash)
        assertTrue(transaction.pending)
    }

    private fun transferMessage(): ByteArray {
        val payer = PublicKey(account.publicKey.toBase58())
        return TransactionMessage.newMessage(payer, BLOCKHASH, TransferInstruction(payer, PublicKey(recipient), 1_000))
            .serialize()
    }

    private fun unsigned(message: ByteArray) = byteArrayOf(1) + ByteArray(64) + message

    private fun TestScope.kit(): SolanaKit {
        val url = server.url("/").toUrl()
        val router = FailoverRpcRouter(
            publicEndpoint = RPCEndpoint.custom(url, url, Network.mainnetBeta),
            keys = ApiKeyRotation.forNetwork(Network.mainnetBeta, emptyList()),
            alchemy = AlchemyEndpoint(),
            pacer = PublicPacer(testScheduler.timeSource),
            networkErrorListener = null,
        )
        val address = Address(account.publicKey.toBase58())
        val syncState = SolanaKit.SyncState.Synced()
        return SolanaKit(
            apiSyncer = mockk(relaxed = true),
            balanceManager = mockk(relaxed = true),
            tokenAccountManager = mockk(relaxed = true),
            transactionManager =
                TransactionManager(address, storage, Action(Api(router), emptyList()), mockk(), router),
            syncManager = mockk<SyncManager> {
                every { balanceSyncState } returns syncState
                every { tokenBalanceSyncState } returns syncState
                every { transactionsSyncState } returns syncState
            },
            rpcSource = mockk(relaxed = true),
            address = address,
            router = router,
        )
    }

    private suspend fun unconfirmedOf(send: suspend () -> Unit): SolanaKit.BroadcastUnconfirmed {
        try {
            send()
        } catch (error: SolanaKit.BroadcastUnconfirmed) {
            return error
        }
        throw AssertionError("Sent")
    }

    private fun result(value: String): MockResponse {
        val context = """{"slot":1,"apiVersion":"2.0"}"""
        return MockResponse().setBody("""{"jsonrpc":"2.0","result":{"context":$context,"value":$value},"id":"1"}""")
    }

    private companion object {
        val BLOCKHASH: String = Base58.encode(ByteArray(32) { 5 })
    }
}
