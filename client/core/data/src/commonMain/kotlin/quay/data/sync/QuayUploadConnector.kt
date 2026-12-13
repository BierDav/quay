package quay.data.sync

import com.powersync.PowerSyncDatabase
import com.powersync.connectors.PowerSyncBackendConnector
import com.powersync.connectors.PowerSyncCredentials
import com.powersync.db.crud.CrudTransaction
import com.powersync.db.crud.UpdateType
import quay.api.QuayApiClient
import quay.api.generated.models.SyncOperationDTO
import quay.api.generated.models.UploadSyncInputBody
import quay.data.model.syncOperationId

/**
 * Thrown for transient sync upload failures (`401`, `408`, `429`, `5xx`) so PowerSync
 * leaves the transaction in `ps_crud` and retries with backoff.
 */
class SyncUploadRetryException(val statusCode: Int, message: String = "Sync upload failed with HTTP $statusCode") :
    IllegalStateException(message)

/**
 * Bridges PowerSync's local SQLite write queue (`ps_crud`) with Quay's generated
 * HTTP SDK (`POST /v1/sync/upload`) and fetches short-lived PowerSync JWTs.
 *
 * Callers must supply a durable, unique [queueId] persisted per local SQLite database
 * (for example via [ProfileSyncStore]) so retries send the identical `opId` while two
 * independent devices editing the same slot never produce colliding `opId`s.
 */
class QuayUploadConnector(
    private val apiClient: QuayApiClient,
    private val syncEndpointProvider: suspend () -> PowerSyncCredentials,
    private val queueId: String,
    private val onRejectedTransaction: (transaction: CrudTransaction, statusCode: Int) -> Unit = { _, _ -> },
) : PowerSyncBackendConnector() {
    init {
        require(queueId.isNotBlank()) { "queueId must be a durable, non-blank queue identifier" }
    }

    override suspend fun fetchCredentials(): PowerSyncCredentials = syncEndpointProvider()

    override suspend fun uploadData(database: PowerSyncDatabase) {
        while (true) {
            val transaction = database.getNextCrudTransaction() ?: return
            uploadTransaction(transaction)
        }
    }

    internal suspend fun uploadTransaction(transaction: CrudTransaction) {
        if (transaction.crud.isEmpty()) {
            transaction.complete(null)
            return
        }

        if (transaction.crud.size > MAX_OPERATIONS_PER_TRANSACTION) {
            // Enforce the server's single-transaction cap before making any HTTP call so
            // one local PowerSync transaction can never partially commit across requests.
            onRejectedTransaction(transaction, HTTP_CONTENT_TOO_LARGE)
            transaction.complete(null)
            return
        }

        val operations = buildList(transaction.crud.size) {
            for (entry in transaction.crud) {
                val op = when (entry.op) {
                    UpdateType.PUT -> SyncOperationDTO.Op.PUT

                    // Progress rows sync exclusively as whole-slot PUT snapshots so column-diff
                    // PATCHes cannot drop watch-state resets and untimestamped DELETEs cannot
                    // reorder against updates. Reject disallowed ops atomically upfront.
                    UpdateType.PATCH,
                    UpdateType.DELETE,
                    -> {
                        onRejectedTransaction(transaction, HTTP_UNPROCESSABLE_ENTITY)
                        transaction.complete(null)
                        return
                    }
                }
                val jsonData = entry.opData?.jsonValues
                add(
                    SyncOperationDTO(
                        id = entry.id,
                        op = op,
                        opId = syncOperationId(
                            queueId = queueId,
                            transactionId = entry.transactionId ?: transaction.transactionId,
                            clientId = entry.clientId,
                            op = entry.op.name,
                            table = entry.table,
                            rowId = entry.id,
                            data = jsonData,
                        ),
                        table = entry.table,
                        `data` = jsonData,
                    ),
                )
            }
        }

        val response = apiClient.sync.uploadSyncTransaction(
            UploadSyncInputBody(operations = operations),
        )
        when (val status = response.status) {
            in HTTP_SUCCESS_RANGE -> transaction.complete(null)

            in HTTP_CLIENT_ERROR_RANGE -> {
                if (status in RETRYABLE_CLIENT_STATUSES) {
                    throw SyncUploadRetryException(status)
                }
                // Terminal 4xx (e.g. 422 invalid/obsolete mutation): drop transaction
                // after reporting so the offline upload queue never wedges permanently.
                onRejectedTransaction(transaction, status)
                transaction.complete(null)
            }

            else -> throw SyncUploadRetryException(status)
        }
    }

    companion object {
        internal const val MAX_OPERATIONS_PER_TRANSACTION = 1000
        internal const val HTTP_CONTENT_TOO_LARGE = 413
        internal const val HTTP_UNPROCESSABLE_ENTITY = 422
        private val HTTP_SUCCESS_RANGE = 200..299
        private val HTTP_CLIENT_ERROR_RANGE = 400..499
        private val RETRYABLE_CLIENT_STATUSES = setOf(401, 408, 429)
    }
}
