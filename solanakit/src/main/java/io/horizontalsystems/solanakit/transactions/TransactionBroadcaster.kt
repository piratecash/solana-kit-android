package io.horizontalsystems.solanakit.transactions

import com.solana.api.SendTransactionRequest
import io.horizontalsystems.solanakit.SolanaKit
import io.horizontalsystems.solanakit.network.BroadcastAttempts
import io.horizontalsystems.solanakit.network.FailoverRpcRouter
import io.horizontalsystems.solanakit.network.RpcOutcome
import io.horizontalsystems.solanakit.network.failureText
import io.horizontalsystems.solanakit.network.hasResult
import io.horizontalsystems.solanakit.network.isRefusal
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.sol4k.exception.RpcException
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/**
 * Sends a signed transaction once per node and tells its outcome: the signature when the network has it, the original
 * error when it was not sent or was refused, [SolanaKit.BroadcastUnconfirmed] when nobody knows.
 */
internal class TransactionBroadcaster(
    private val router: FailoverRpcRouter,
    private val lookupDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Tries every API key, then the public node. */
    suspend fun send(base64Encoded: String, signature: String): String =
        broadcast(base64Encoded, signature, singleKey = false) { Error(it.failureText()) }

    /** Tries one API key, then the public node. */
    suspend fun sendDirect(base64Encoded: String, signature: String): String =
        broadcast(base64Encoded, signature, singleKey = true) { it.toDirectError() }

    private suspend fun broadcast(
        base64Encoded: String,
        signature: String,
        singleKey: Boolean,
        toError: (RpcOutcome<String>) -> Throwable,
    ): String {
        val attempts = BroadcastAttempts()
        val outcome = router.broadcast(SendTransactionRequest(base64Encoded), attempts, singleKey)
        if (outcome.hasResult()) return signature

        val error = toError(outcome)
        if (attempts.count == 0) throw error
        if (outcome.isRefusal() && error.isKnownSubmittedTransactionError()) return signature

        // An earlier POST of the walk may have been taken, so a refusal proves something only when it is alone.
        val refused = outcome.isRefusal() && attempts.count == 1
        val found = if (refused) isOnChain(signature) else awaitOnChain(signature)
        if (found) return signature
        throw if (refused) error else SolanaKit.BroadcastUnconfirmed(signature, error)
    }

    private suspend fun awaitOnChain(signature: String): Boolean =
        withTimeoutOrNull(15.seconds) {
            while (!isOnChain(signature)) delay(1.seconds)
            true
        } == true

    /** The request blocks its thread and ignores a timeout, so it runs in a job of its own that can be abandoned. */
    private suspend fun isOnChain(signature: String): Boolean {
        val scope = CoroutineScope(lookupDispatcher)
        val lookup = scope.async { router.signatureStatuses(signature)?.firstOrNull() != null }
        return try {
            withTimeoutOrNull(5.seconds) { lookup.await() } == true
        } finally {
            // Cancelling disconnects, and that waits for a read stalled in the middle of an answer.
            scope.launch { lookup.cancel() }
        }
    }

    private fun RpcOutcome<String>.toDirectError(): Throwable = when (this) {
        is RpcOutcome.NodeError -> RpcException(error.code, error.message, rawResponse = error.toString())
        is RpcOutcome.TransportFailure -> error
        is RpcOutcome.HttpFailure -> IOException("HTTP $status")
        else -> IOException(failureText())
    }
}
