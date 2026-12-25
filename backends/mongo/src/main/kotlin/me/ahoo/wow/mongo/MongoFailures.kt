/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.mongo

import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoCommandException
import com.mongodb.MongoConnectionPoolClearedException
import com.mongodb.MongoException
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.MongoNodeIsRecoveringException
import com.mongodb.MongoNotPrimaryException
import com.mongodb.MongoSocketException
import com.mongodb.MongoTimeoutException
import com.mongodb.MongoWriteConcernException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AppendOutcome
import org.bson.BsonMaximumSizeExceededException
import org.bson.codecs.configuration.CodecConfigurationException

/**
 * Tells a transient failure of MongoDB from a defect: the first is a [StorageUnavailableException], so the runtime
 * answers it as a retryable error, the second stays the driver's exception.
 *
 * Transient are a socket that failed or timed out ([MongoSocketException]), no server selected in time
 * ([MongoTimeoutException]), a pool cleared after a failure ([MongoConnectionPoolClearedException]), a primary that
 * stepped down or a node recovering ([MongoNotPrimaryException], [MongoNodeIsRecoveringException]), and an error the
 * server labels transient (`TransientTransactionError`, `RetryableWriteError`).
 */
internal object MongoFailures {
    /** The server's error code of a document beyond the BSON size limit. */
    const val BSON_OBJECT_TOO_LARGE = 10334

    /**
     * The server's error code of a document an upsert would insert beyond the 16 MiB BSON size limit, where an insert
     * gets [BSON_OBJECT_TOO_LARGE].
     */
    const val UPSERT_TOO_LARGE = 17420

    /** The server's error code of an update that would make a stored document exceed the 16 MiB BSON size limit. */
    const val UPDATE_TOO_LARGE = 17419

    /** The server's refusal of an action the account is not granted. */
    const val UNAUTHORIZED = 13

    /** The server's refusal of a document its collection's validator does not take. */
    const val DOCUMENT_VALIDATION_FAILURE = 121

    /** The server's refusal of a value a command may not take, among them a hint that names no index (`BadValue`). */
    const val BAD_VALUE = 2

    /** What the server says of a hint that names no index of the collection: [BAD_VALUE]'s text for it. */
    private const val NO_HINTED_INDEX = "hint provided does not correspond to an existing index"

    /** The label of an error whose attempt the server says wrote nothing. */
    const val NO_WRITES_PERFORMED = "NoWritesPerformed"

    private val TOO_LARGE = setOf(BSON_OBJECT_TOO_LARGE, UPSERT_TOO_LARGE, UPDATE_TOO_LARGE)

    private val TRANSIENT_LABELS = listOf(
        MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL,
        "RetryableWriteError",
    )

    /**
     * A short, call-independent summary of [failure]: its code and code name when known, never the driver's whole
     * message, which may quote the command document, its session id (`lsid`) and `maxTimeMS` (#8182).
     */
    fun summaryOf(failure: MongoException): String {
        val codeName = (failure as? MongoCommandException)?.errorCodeName?.takeIf { it.isNotEmpty() }
            ?: if (failure.code == UNAUTHORIZED) "Unauthorized" else null
        return when {
            failure.code >= 0 && codeName != null -> "code ${failure.code}, $codeName"
            failure.code >= 0 -> "code ${failure.code}"
            else -> failure.javaClass.simpleName
        }
    }

    /**
     * Whether [failure], or one of its write errors, refuses a write because the index its hint names does not exist:
     * the collection no longer has the unique key the write stands on (#8171). The refused write wrote nothing.
     */
    fun isHintRefused(failure: MongoException): Boolean =
        isHintRefused(failure.code, failure.message) ||
            failure is MongoBulkWriteException && failure.writeErrors.any { isHintRefused(it.code, it.message) }

    private fun isHintRefused(code: Int, message: String?): Boolean =
        code == BAD_VALUE && message?.contains(NO_HINTED_INDEX) == true

    /** Whether [failure] is a transient failure of the server or the connection. */
    fun isTransient(failure: MongoException): Boolean =
        failure is MongoSocketException ||
            failure is MongoTimeoutException ||
            failure is MongoConnectionPoolClearedException ||
            failure is MongoNotPrimaryException ||
            failure is MongoNodeIsRecoveringException ||
            TRANSIENT_LABELS.any(failure::hasErrorLabel)

    /**
     * The driver's internal write-concern-with-response wrapper class name, matched by name to avoid compile-time
     * coupling to `com.mongodb.internal.*`.
     */
    private const val WRITE_CONCERN_WITH_RESPONSE =
        "com.mongodb.internal.connection.MongoWriteConcernWithResponseException"

    /**
     * Whether a write that failed with [failure] may have been applied all the same: a timeout (server selection, the
     * operation's time limit) or a failed socket left its result unknown, and so did a write concern the server could
     * not confirm, such as a primary that stepped down before a majority had the write (the write is on the primary,
     * kept if it replicated, rolled back if not; the driver reports it with the response it retries on when its retry
     * fails too). Any other failure the server answered, for the attempt it names: a retry's answer may hide an
     * earlier attempt that was applied, which only [wroteNothing] rules out.
     */
    fun isWriteUnknown(failure: MongoException): Boolean =
        failure is MongoTimeoutException ||
            failure is MongoSocketException ||
            failure is MongoExecutionTimeoutException ||
            failure is MongoWriteConcernException ||
            isWriteConcernWithResponse(failure)

    private fun isWriteConcernWithResponse(failure: MongoException): Boolean =
        generateSequence<Class<*>>(failure.javaClass) { it.superclass }
            .any { it.name == WRITE_CONCERN_WITH_RESPONSE }

    /**
     * Whether a write that failed with [failure] surely applied nothing, so that its caller may answer it as having
     * written nothing: once its insert was sent, an event log's append answers [AppendOutcome.Unwritable] only for such
     * a failure, and the kernel then compensates its command.
     * An allowlist: any other failure may hide an attempt that was applied (#8079). Retryable writes, the driver's
     * default, which a store takes as on since it is not told whether a client turned them off, try a failed insert
     * again, and the driver throws the last attempt's error alone, attaching the earlier ones nowhere: a retry refused
     * (`NotWritablePrimary`, or 13 for want of a grant) hides a first attempt that was applied and replicated. Surely
     * nothing are:
     * - an error labelled [NO_WRITES_PERFORMED]: the driver keeps the error before a retry's that carries the label,
     *   so one it throws with it is the first attempt's, every later attempt's carrying it too: no attempt wrote;
     * - a refusal the server decides as it executes the document, one beyond the size limit ([isTooLarge]) or one its
     *   collection's validator refuses ([DOCUMENT_VALIDATION_FAILURE]): the server answers a retried statement from its
     *   record of executed ones before it executes it again, so a retry of an applied attempt never meets it, and an
     *   attempt it refused wrote nothing;
     * - a failure the driver throws only as it encodes the command, before it sends it (`InternalStreamConnection`
     *   encodes the message, then sends it): a document past its size check ([BsonMaximumSizeExceededException],
     *   `BsonWriterHelper` and `BsonBinaryWriter`), or a value no codec takes ([CodecConfigurationException],
     *   `ProvidersCodecRegistry`; the reply is decoded with the driver's own `BsonDocument` codec). Every attempt
     *   encodes the same documents, so the first one failed there too, and none was sent;
     * - this node's client refusing the call as it closes ([isClientClosed]): the cluster refuses it as it selects a
     *   server (`BaseCluster.selectServer`), the session pool as it gives the implicit session, before the first
     *   attempt is sent. A retry that fails as it takes its server or connection is wrapped
     *   (`SyncOperationHelper.withSuppliedResource`) and gives way to the attempt before it
     *   (`CommandOperationHelper.chooseRetryableWriteException`), whose error is then the one thrown.
     *
     * Any other failure that is no [MongoException] is not proof: its class alone does not say when it was thrown, and
     * one thrown while the reply is decoded comes after the server applied the write.
     */
    fun wroteNothing(failure: RuntimeException): Boolean = when (failure) {
        is MongoException ->
            failure.hasErrorLabel(NO_WRITES_PERFORMED) ||
                isTooLarge(failure) ||
                failure.code == DOCUMENT_VALIDATION_FAILURE

        else ->
            failure is BsonMaximumSizeExceededException ||
                failure is CodecConfigurationException ||
                isClientClosed(failure)
    }

    /**
     * Whether [failure] is the server refusing a document beyond its size limit (`BSONObjectTooLarge` on an insert,
     * [UPSERT_TOO_LARGE] on an upsert, [UPDATE_TOO_LARGE] on an update of a stored one): the document can never be
     * stored, so it is refused rather than left unknown. A bulk write's failure is none, whose code is the driver's
     * own and whose other documents may be written: [refusalOf] reads its write errors.
     * The driver usually refuses a document whose command exceeds its own check before sending it, with a
     * `BsonMaximumSizeExceededException`, which is no [MongoException].
     */
    fun isTooLarge(failure: MongoException): Boolean = failure.code in TOO_LARGE

    /**
     * [failure] as the [StorageRefusedException] every backend refuses a value with, when [document] is one the store
     * can never take, else null: a document beyond the size limit, refused by the driver before it is sent
     * ([BsonMaximumSizeExceededException], no [MongoException]) or by the server ([isTooLarge], of a bulk write in one
     * of its write errors); or one BSON cannot hold, as [ExactBson] refuses it (an [IllegalArgumentException]). Writing
     * it again fails the same way.
     */
    fun refusalOf(document: String, failure: Exception): StorageRefusedException? = when (failure) {
        is StorageRefusedException -> failure
        is BsonMaximumSizeExceededException ->
            StorageRefusedException("MongoDB refused $document: it is beyond the document size limit.", failure)
        is MongoException -> failure.takeIf { isTooLarge(it) || holdsTooLarge(it) }?.let {
            StorageRefusedException("MongoDB refused $document: it is beyond the document size limit.", it)
        }
        is IllegalArgumentException -> StorageRefusedException("MongoDB refused $document: $failure", failure)
        else -> null
    }

    private fun holdsTooLarge(failure: MongoException): Boolean =
        failure is MongoBulkWriteException && failure.writeErrors.any { it.code in TOO_LARGE }

    /**
     * [write]'s result, [document] thrown as a [StorageRefusedException] when the store can never take it
     * ([refusalOf]): refused for good, so its aggregate is parked at once rather than retried.
     */
    fun <T> refusing(document: String, write: () -> T): T {
        val failure: RuntimeException = try {
            return write()
        } catch (tooLarge: BsonMaximumSizeExceededException) {
            tooLarge
        } catch (mongo: MongoException) {
            mongo
        } catch (notBson: IllegalArgumentException) {
            notBson
        }
        throw refusalOf(document, failure) ?: failure
    }

    /**
     * Whether [failure] is the driver refusing a call on this node's client as it closes: this node is shutting down,
     * as in a rolling restart, and the call sent nothing (#6747). The driver closes the client's server session pool
     * first, ending its sessions with a round trip to the server, then its cluster, and says so with one of two
     * [IllegalStateException]s. Each is matched by its whole message, so that any other of the driver's state checks
     * stays a defect:
     * - `state should be: server session pool is open`: a call in that round trip selected a server, and the session
     *   pool refused it its implicit session.
     * - `state should be: open`: the cluster refused a call before it selected a server, once the client was closed.
     *   The driver says the same of its other closed resources, a client session and a pooled connection. Neither is
     *   ever used closed here: a call that opens a session (the log's tails, a checkpoint store's `begin`) closes it
     *   once it is done with it, and the connections are the driver's own. So here it is the closed client.
     */
    fun isClientClosed(failure: Throwable): Boolean =
        failure is IllegalStateException && failure.message in CLIENT_CLOSED

    /**
     * [failure] as a [StorageUnavailableException] when it [isTransient], or when this node's client is closed
     * ([isClientClosed]): either way the runtime answers a retryable error, which a caller retries, on another node
     * once this one has stopped. Any other failure as it is.
     */
    fun translate(failure: RuntimeException): RuntimeException = when {
        failure is MongoException && isTransient(failure) ->
            StorageUnavailableException("MongoDB is unavailable; retry later.", failure)

        isClientClosed(failure) ->
            StorageUnavailableException("This node's MongoDB client is closed; retry later.", failure)

        else -> failure
    }

    /** The messages of the driver's [IllegalStateException]s on a call to a client that is closing ([isClientClosed]). */
    private val CLIENT_CLOSED = setOf("state should be: server session pool is open", "state should be: open")
}

/**
 * Runs [block] on this dispatcher, a transient [MongoException], or a call to this node's closed client, thrown as a
 * [StorageUnavailableException] ([MongoFailures.translate]).
 */
internal suspend fun <T> CoroutineDispatcher.mongo(block: suspend CoroutineScope.() -> T): T = withContext(this) {
    try {
        block()
    } catch (failure: MongoException) {
        throw MongoFailures.translate(failure)
    } catch (failure: IllegalStateException) {
        throw MongoFailures.translate(failure)
    }
}

/**
 * [mongo] for a read its caller may give up on: cancelling the caller interrupts the thread blocked in the driver, which
 * closes the connection's socket, so the read ends at once and its connection leaves the pool instead of waiting out
 * the store's operation timeout. Only for reads: a write interrupted half-way has an unknown outcome.
 */
internal suspend fun <T> CoroutineDispatcher.mongoRead(block: () -> T): T = runInterruptible(this) {
    try {
        block()
    } catch (failure: InterruptedException) {
        throw failure
    } catch (failure: MongoException) {
        rethrowIfInterrupted(failure)
        throw MongoFailures.translate(failure)
    } catch (failure: IllegalStateException) {
        rethrowIfInterrupted(failure)
        throw MongoFailures.translate(failure)
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
        // The driver reports its interruption as a failure of its own, which block may have translated: it is the
        // caller's cancellation.
        rethrowIfInterrupted(failure)
        throw failure
    }
}

/** Converts [failure] into an [InterruptedException] when the read thread was interrupted by caller cancellation. */
private fun rethrowIfInterrupted(failure: Exception) {
    if (Thread.currentThread().isInterrupted) {
        throw InterruptedException(failure.message).apply { initCause(failure) }
    }
}
