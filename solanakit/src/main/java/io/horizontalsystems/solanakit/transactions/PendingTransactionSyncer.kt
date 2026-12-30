package io.horizontalsystems.solanakit.transactions

import com.solana.api.Api
import com.solana.api.GetSignatureStatusesRequest
import com.solana.api.getBlockHeight
import com.solana.models.SignatureStatusRequestConfiguration
import com.solana.networking.postJsonRpc
import com.solana.networking.serialization.serializers.solana.SolanaResponseSerializer
import io.horizontalsystems.solanakit.database.transaction.TransactionStorage
import io.horizontalsystems.solanakit.models.Transaction
import io.horizontalsystems.solanakit.network.FailoverRpcRouter
import io.horizontalsystems.solanakit.network.RpcOutcome
import io.horizontalsystems.solanakit.network.SolanaNetworkErrorListener
import io.horizontalsystems.solanakit.network.emitSafely
import io.horizontalsystems.solanakit.network.toSolanaNetworkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.net.HttpURLConnection
import java.util.logging.Logger

/** The SolanaKT model reads neither a null status nor a plain string error. */
@Serializable
internal class SignatureOutcome(val err: JsonElement? = null)

private val signatureOutcomesSerializer = SolanaResponseSerializer(ListSerializer(SignatureOutcome.serializer().nullable))

/** Null when the public node gave no usable answer; a null item when it does not know the [signature]. */
internal suspend fun FailoverRpcRouter.signatureStatuses(signature: String): List<SignatureOutcome?>? {
    val request = GetSignatureStatusesRequest(
        listOf(signature),
        SignatureStatusRequestConfiguration(searchTransactionHistory = true),
    )
    val outcome = execute(request, signatureOutcomesSerializer, publicOnly = true)
    return (outcome as? RpcOutcome.Success)?.result
}

class PendingTransactionSyncer(
    private val rpcClient: Api,
    private val storage: TransactionStorage,
    private val transactionManager: TransactionManager,
    private val router: FailoverRpcRouter,
    private val networkErrorListener: SolanaNetworkErrorListener?
) {
    private val logger = Logger.getLogger("PendingTransactionSyncer")

    suspend fun sync() {
        val pendingTransactions = storage.pendingTransactions()
        val currentBlockHeight = try {
            rpcClient.getBlockHeight().getOrThrow()
        } catch (error: Throwable) {
            return
        }

        val (external, own) = pendingTransactions
            .mapNotNull { finishedOrNull(it, currentBlockHeight) }
            .partition { it.external }

        storage.deleteExternalTransactions(external.map { it.hash })
        storage.updateTransactions(own)

        if (own.isNotEmpty()) {
            transactionManager.notifyTransactionsUpdate(storage.getFullTransactions(own.map { it.hash }))
        }
    }

    /** Null while the transaction must stay pending: a failed or timed out request says nothing about it. */
    private suspend fun finishedOrNull(pendingTx: Transaction, blockHeight: Long): Transaction? =
        withTimeoutOrNull(TRANSACTION_TIMEOUT) {
            rpcClient.getTransaction(pendingTx.hash).fold(
                onSuccess = { pendingTx.copy(pending = false, error = it.meta?.err?.toString()) },
                onFailure = { error ->
                    logger.info("getTransaction failed: ${error.message ?: error.javaClass.simpleName}")
                    if (error is TransactionNotFoundException) resendOrExpire(pendingTx, blockHeight) else null
                },
            )
        }

    private suspend fun resendOrExpire(pendingTx: Transaction, blockHeight: Long): Transaction? {
        val blocksAfterExpiry = blockHeight - pendingTx.lastValidBlockHeight
        if (blocksAfterExpiry > EXPIRY_MARGIN) return landedOrExpired(pendingTx)

        if (blocksAfterExpiry <= 0) sendTransaction(pendingTx.base64Encoded)
        return null
    }

    /** A node may lack the details of a landed transaction, so only a missing signature status fails it. */
    private suspend fun landedOrExpired(pendingTx: Transaction): Transaction? {
        val statuses = router.signatureStatuses(pendingTx.hash) ?: return null
        val status = statuses.getOrElse(0) { return null }

        val error = if (status == null) "BlockHash expired" else status.err?.toString()
        return pendingTx.copy(pending = false, error = error)
    }

    private suspend fun sendTransaction(encodedTransaction: String) {
        val body = "{" +
                "\"method\": \"sendTransaction\", " +
                "\"jsonrpc\": \"2.0\", " +
                "\"id\": ${System.currentTimeMillis()}, " +
                "\"params\": [" +
                "\"$encodedTransaction\", " +
                "{" +
                "\"encoding\": \"base64\"," +
                "\"skipPreflight\": false," +
                "\"preflightCommitment\": \"confirmed\"," +
                "\"maxRetries\": 0" +
                "}" +
                "]" +
                "}"
        try {
            router.withDirectUrl(SEND_TRANSACTION) { url ->
                val response = postJsonRpc(url, body)
                if (response.status != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${response.status}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            networkErrorListener.emitSafely {
                router.endpoint.url.toSolanaNetworkError(
                    source = "solana-rpc-pending",
                    method = SEND_TRANSACTION,
                    throwable = e
                )
            }
        }
    }

    private companion object {
        const val SEND_TRANSACTION = "sendTransaction"
        const val TRANSACTION_TIMEOUT = 20_000L

        /** The node that answers "not found" may lag behind the one that gave the block height. */
        const val EXPIRY_MARGIN = 150L
    }
}
