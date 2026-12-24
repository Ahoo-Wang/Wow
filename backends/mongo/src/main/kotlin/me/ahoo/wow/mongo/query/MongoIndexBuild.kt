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

package me.ahoo.wow.mongo.query

import com.mongodb.MongoCommandException
import com.mongodb.MongoException
import com.mongodb.client.MongoDatabase
import org.bson.Document
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One build of [index] on [collection] ([MongoQueryIndexManagement]): a `createIndexes` of a comment of its own, by
 * which its operation is told from every other, watched while it runs on a replica set.
 *
 * - **Its first lock.** A build takes the collection's exclusive lock as it starts, and a write that comes while it
 *   waits for it queues behind it: behind a transaction that holds the collection, as long as that transaction lasts.
 *   So its operation still waiting for that lock after [START_LOCK_WAIT] is killed, nothing of the build being done
 *   yet. The lock may be granted between the look and the kill: the build that had just begun is aborted, and built
 *   again when the caller asks again.
 * - **Another's build.** A `createIndexes` of an index whose build another one already runs waits for that build to
 *   end. Its operation is then not waiting for a lock, and an earlier one of the same index runs: it is killed, which
 *   leaves the other build running, and the build is answered as that one's.
 * - **Once it started**, once the build is listed, it is no longer looked at: its commit waits for transactions
 *   without holding writes back.
 * - **Through a mongos ([everyShard])** a build is not watched: `$currentOp` shows a shard's operations, and `killOp`
 *   ends them, only to a user granted `inprog` and `killop` on the cluster, which a node's role is not. A build there
 *   waits behind a transaction holding the collection on a shard, and writes behind it, as long as the transaction
 *   lasts: an operator's own, which MongoDB ends at its `transactionLifetimeLimitSeconds` (60 s by default). Wow opens
 *   no transaction on log or snapshot collections (only on `wow_checkpoint` when a subscription begins a partition).
 */
internal class MongoIndexBuild(
    private val database: MongoDatabase,
    private val admin: MongoDatabase,
    private val collection: String,
    private val index: MongoQueryIndex,
    private val everyShard: Boolean,
) {
    private val tag = "$COMMENT ${UUID.randomUUID()}"

    /** Whether a look at this build failed: warned of once, then only at debug. */
    private var unwatched = false

    /** What a build came to. */
    enum class Outcome {
        /** Built, on a shard at least. */
        BUILT,

        /** It stood already, on every shard. */
        STOOD,

        /** Killed while it waited for the collection's first lock: answered as building, waiting for it. */
        KILLED,

        /** Ended before it finished by another's kill: nothing of it is left, and it is answered as building. */
        INTERRUPTED,

        /** Another's build of the index runs: answered as that build. */
        JOINED,
    }

    /** What the watch did to the build's operations. */
    private enum class Watch { NONE, KILLED, JOINED }

    /** Runs the build: what it came to. A specification MongoDB counts as another index's refuses it. */
    fun run(): Outcome {
        log.info(if (everyShard) "Ensuring the query index {}." else "Creating the query index {}.", index)
        val task = FutureTask { database.runCommand(createIndexes()) }
        Thread.ofVirtual().name("wow-index-build").start(task)
        val watch = if (everyShard) Watch.NONE else watch(task)
        val reply = try {
            task.get()
        } catch (failure: ExecutionException) {
            return outcomeOf(failure, watch)
        }
        // A mongos answers each shard's reply under `raw`.
        val replies = reply.get("raw", Document::class.java)?.values?.filterIsInstance<Document>() ?: listOf(reply)
        val built = replies.any { shard ->
            (shard["numIndexesAfter"] as? Number)?.toInt() != (shard["numIndexesBefore"] as? Number)?.toInt()
        }
        return if (built) Outcome.BUILT else Outcome.STOOD
    }

    /** The `createIndexes` of the index, at the database's write concern, of the build's comment. */
    private fun createIndexes(): Document {
        val spec = Document("key", index.keyDocument()).append("name", index.name)
        if (index.sparse) spec["sparse"] = true
        index.partialFilter()?.let { spec["partialFilterExpression"] = it }
        return Document("createIndexes", collection).append("indexes", listOf(spec))
            .append("writeConcern", database.writeConcern.asDocument()).append("comment", tag)
    }

    /** Watches [task] until it answers, or, on a replica set, until the build is listed: what it did to it. */
    private fun watch(task: FutureTask<Document>): Watch {
        var waitingSince: TimeSource.Monotonic.ValueTimeMark? = null
        while (!task.isDone) {
            val look = look()
            if (look != null) {
                if (look.joined()) {
                    log.info(
                        "The query index {} of {} is built by another: answered as its build.",
                        index.name,
                        collection
                    )
                    kill(look.ours)
                    return Watch.JOINED
                }
                val waiting = look.ours.filter { it.getBoolean("waitingForLock", false) }
                waitingSince = if (waiting.isEmpty()) null else waitingSince ?: TimeSource.Monotonic.markNow()
                if (waitingSince != null && waitingSince.elapsedNow() > START_LOCK_WAIT) {
                    log.info(
                        "The query index {} waits for the lock of {}: given up, asked again later.",
                        index.name,
                        collection
                    )
                    kill(waiting)
                    return Watch.KILLED
                }
                if (look.ours.isNotEmpty() && waiting.isEmpty() && listed()) return Watch.NONE
            }
            // Until the next look, or until the command answers: one that stands already answers in milliseconds. A
            // failure is the command's answer, which run() reads; an interrupt leaves as it came.
            try {
                task.get(POLL.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            } catch (ignored: TimeoutException) {
                // Not answered yet: looked at again.
            } catch (ignored: ExecutionException) {
                return Watch.NONE
            }
        }
        return Watch.NONE
    }

    /** The operations of `createIndexes` of the index: this build's, and others'. */
    private class Look(val ours: List<Document>, val others: List<Document>) {
        /**
         * Whether this build waits for another's: none of its operations waits for a lock, and an earlier one of the
         * index runs on the same server.
         */
        fun joined(): Boolean = ours.isNotEmpty() && ours.none { it.getBoolean("waitingForLock", false) } &&
            others.any { other -> ours.any { ageOf(other) > ageOf(it) } }

        /** How long [operation] has run, as `$currentOp` says it. */
        private fun ageOf(operation: Document): Long = (operation["microsecs_running"] as? Number)?.toLong() ?: 0L
    }

    /** The operations of this user's `createIndexes` of the index, null when `$currentOp` failed this time. */
    private fun look(): Look? = try {
        val operations = admin.aggregate(
            listOf(
                Document("\$currentOp", Document()),
                Document(
                    "\$match",
                    Document("command.createIndexes", collection).append("command.indexes.name", index.name)
                        .append("desc", Document("\$not", Document("\$regex", "^IndexBuildsCoordinator"))),
                ),
            ),
        ).into(ArrayList())
        val (ours, others) = operations.partition { it.get("command", Document::class.java)?.getString("comment") == tag }
        Look(ours, others)
    } catch (failure: MongoException) {
        if (unwatched) {
            log.debug("The build of the query index {} could not be looked at again.", index.name, failure)
        } else {
            unwatched = true
            log.warn(
                "The build of the query index {} of {} could not be looked at: it goes on unwatched until a look " +
                    "succeeds, and meanwhile a write may queue behind it while it waits for the collection's lock " +
                    "behind an open transaction, as through a mongos.",
                index.name,
                collection,
                failure,
            )
        }
        null
    }

    /** Kills [operations]. */
    private fun kill(operations: List<Document>) {
        operations.mapNotNull { it["opid"] }.forEach { admin.runCommand(Document("killOp", 1).append("op", it)) }
    }

    /** Whether the index is listed, standing or building: the build has started. */
    private fun listed(): Boolean = try {
        database.runCommand(Document("listIndexes", collection).append("cursor", Document("batchSize", Int.MAX_VALUE)))
            .let { it["cursor"] as Document }.getList("firstBatch", Document::class.java)
            .any { it.getString("name") == index.name }
    } catch (failure: MongoException) {
        false
    }

    /** What a build that failed came to: an end to answer, or a failure to throw. */
    private fun outcomeOf(failure: ExecutionException, watch: Watch): Outcome {
        val cause = failure.cause ?: failure
        if (cause is MongoCommandException) {
            when {
                watch == Watch.KILLED -> return Outcome.KILLED
                watch == Watch.JOINED -> return Outcome.JOINED
                cause.errorCode == INTERRUPTED_CODE -> return Outcome.INTERRUPTED
                cause.errorCode == INDEX_OPTIONS_CONFLICT -> throw refusal(cause)
            }
        }
        throw cause
    }

    /** The refusal of the index, which MongoDB counts as the same as an index it names. */
    private fun refusal(cause: MongoCommandException): IllegalStateException {
        // "An equivalent index already exists with a different name and options. ..., existing index: {..., name: "x"}"
        val message = cause.errorMessage
        val existing = EXISTING.find(message)?.groupValues?.get(1)
            ?: message.substringAfter("different name: ", "").trim().ifEmpty { "another index" }
        return IllegalStateException(
            "MongoDB refuses the query index ${index.name} of $collection: it holds $existing, of the same keys and " +
                "filter but other options, and counts the two as one index. Drop $existing, or make it exactly as " +
                "planned (${index.definition()}), then start again.",
            cause,
        )
    }

    companion object {
        private val log = LoggerFactory.getLogger(MongoQueryIndexes::class.java)

        /**
         * The longest a build waits for the collection's first lock before it is killed and asked again: the most a
         * write queues behind it. Ordinary writes hold that lock for milliseconds; only a transaction holds it for long.
         */
        val START_LOCK_WAIT: Duration = 1.seconds

        const val WAITING = "waiting for the collection's lock"
        const val INTERRUPTED_PHASE = "interrupted before it finished"
        private val POLL: Duration = 50.milliseconds

        private const val COMMENT = "wow-index-build"
        private const val INTERRUPTED_CODE = 11601
        private const val INDEX_OPTIONS_CONFLICT = 85

        /** The name of the index a refusal of an equivalent one names. */
        private val EXISTING = Regex("""existing index: .*?name: "([^"]+)"""")
    }
}
