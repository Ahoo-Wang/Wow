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

package me.ahoo.wow.migrate

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Accumulators
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Filters
import me.ahoo.wow.api.aggregate.AggregateIdLimits.utf8Length
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoDatabases
import org.bson.Document
import org.bson.conversions.Bson
import tools.jackson.databind.JsonNode

/** A 9.x processor: its bounded context (`contextName`) and its name (`processorName`). */
internal data class NineXProcessor(val context: String, val processor: String) {
    override fun toString(): String = "$context.$processor"
}

/** A 9.x processor function, as a 9.x `ExecutionFailed` records it (`FunctionInfoData`). */
internal data class NineXFunction(val context: String, val processor: String, val name: String) {
    val owner: NineXProcessor get() = NineXProcessor(context, processor)

    override fun toString(): String = "$context.$processor.$name"
}

/**
 * One 9.x `ExecutionFailed` of the 9.x compensation service, read from its snapshot by its storage format
 * (no 9.x module). 9.x's `MongoSnapshotStore` keeps one document per execution in `execution_failed_snapshot` of
 * the compensation service's database, the `ExecutionFailedState` in its `state`:
 *
 * ```json
 * { "_id": "0VYC…", "contextName": "compensation-service", "aggregateName": "execution_failed", "version": 5,
 *   "deleted": false, "state": {
 *     "id": "0VYC…", "status": "FAILED", "recoverable": "RECOVERABLE", "executeAt": 1792004371000,
 *     "eventId": { "id": "…", "aggregateId": { "contextName": "example-service", "aggregateName": "order",
 *                  "aggregateId": "0VY3…", "tenantId": "(0)" }, "version": 1 },
 *     "function": { "functionKind": "EVENT", "contextName": "example-service", "processorName": "OrderSaga",
 *                   "name": "onEvent" },
 *     "error": { "errorCode": "Conflict", "errorMsg": "…", "stackTrace": "…", "succeeded": false },
 *     "retrySpec": { "maxRetries": 5, "minBackoff": 60, "executionTimeout": 30 },
 *     "retryState": { "retries": 1, "retryAt": …, "timeoutAt": …, "nextRetryAt": … },
 *     "isBelowRetryThreshold": true, "isRetryable": true } }
 * ```
 *
 * [function] failed on the event of [aggregate]'s instance [aggregateId] at [version]. [executeAt] is when it last
 * ran; [retries] the automatic retries 9.x made, the last one started at [retryAt] (the failure itself before the
 * first); [maxRetries], [minBackoff] and [executionTimeout] (seconds) its retry spec; [recoverable] the 9.x
 * `RecoverableType`. Neither the message (`errorMsg`) nor the stack trace is read: a parked entry's reason names what
 * failed, never a value it failed on ([CompensationPlan.reasonOf]), and the 9.x execution keeps both.
 */
internal data class NineXExecutionFailed(
    val id: String,
    val function: NineXFunction,
    val functionKind: String,
    val aggregate: NineXAggregate,
    val aggregateId: NineXAggregateId,
    val version: Int,
    val errorCode: String,
    val executeAt: Long,
    val retries: Int,
    val retryAt: Long,
    val maxRetries: Int,
    val minBackoff: Int,
    val executionTimeout: Int,
    val recoverable: String,
    val status: String,
    val deleted: Boolean = false,
) {
    /**
     * Whether the execution still waits: it neither succeeded (status `SUCCEEDED`) nor was skipped (its 9.x
     * aggregate deleted). 9.x settles one in no other way; `FAILED` and `PREPARED` (a retry in flight) both wait.
     */
    val unresolved: Boolean get() = !deleted && status != SUCCEEDED

    /** Why a target that keeps no U+0000 ([MigrationPlan.keepsNul]) cannot park it: a text of its entry holds one; null when none does. */
    fun holdingNul(): String? = listOf(id, errorCode, aggregateId.id, aggregateId.tenantId)
        .firstOrNull { NineXBson.NUL in it }
        ?.let { "its text \"${RefusedIds.shown(it)}\" holds \\u0000, which PostgreSQL keeps in no text" }

    /**
     * Why PostgreSQL's failure ledger cannot index this execution: its seven key texts (`service`,
     * `subscription_context`, `subscription`, `context`, `aggregate`, `tenant_id`, `aggregate_id`) exceed
     * [MAX_INDEXED] bytes in UTF-8 (#10592); null when they fit.
     */
    fun overlongLedgerRow(service: String, subscription: String, target: AggregateType): String? {
        val tenantBytes = utf8Length(aggregateId.tenantId)
        val idBytes = utf8Length(aggregateId.id)
        val total = listOf(service, target.context, subscription, target.context, target.name).sumOf(::utf8Length) +
            tenantBytes + idBytes
        if (total <= MAX_INDEXED) return null
        return "its failure ledger index row is $total bytes (tenantId $tenantBytes bytes, aggregateId $idBytes " +
            "bytes, plus the service, subscription and aggregate names), more than $MAX_INDEXED bytes, which " +
            "PostgreSQL's indexes do not take"
    }

    override fun toString(): String = "$id ($function on $aggregate/$aggregateId v$version)"

    companion object {
        /** The 9.x `ExecutionFailedStatus` of an execution that succeeded on a retry. */
        const val SUCCEEDED: String = "SUCCEEDED"
        private const val UNKNOWN = "UNKNOWN"

        /**
         * Reads an execution from its snapshot [node] (a document of `execution_failed_snapshot`, `_id` its id); a
         * field it needs and lacks fails with a [MigrationException] naming it, and so does a number that is not whole
         * ([requiredInt]).
         */
        fun parse(node: JsonNode): NineXExecutionFailed {
            val id = node.text("_id") ?: node.text("aggregateId")
                ?: throw MigrationException("A 9.x execution has no _id.")
            val subject = "9.x execution $id"
            val state = node.requiredField("state", subject)
            fun text(path: String): String = state.requiredField(path, subject).takeIf { it.isString }?.stringValue()
                ?: throw MigrationException("$subject has no text at $path.")
            fun nonBlankText(path: String): String = text(path).takeIf { it.isNotBlank() }
                ?: throw MigrationException("$subject has no text at $path.")
            return NineXExecutionFailed(
                id = id,
                function = NineXFunction(
                    nonBlankText("function.contextName"),
                    nonBlankText("function.processorName"),
                    nonBlankText("function.name"),
                ),
                functionKind = text("function.functionKind"),
                aggregate = NineXAggregate(
                    nonBlankText("eventId.aggregateId.contextName"),
                    nonBlankText("eventId.aggregateId.aggregateName"),
                ),
                aggregateId = NineXAggregateId(
                    text("eventId.aggregateId.aggregateId"),
                    text("eventId.aggregateId.tenantId")
                ),
                version = state.requiredInt("eventId.version", subject),
                errorCode = text("error.errorCode"),
                executeAt = state.requiredLong("executeAt", subject),
                retries = state.requiredInt("retryState.retries", subject),
                retryAt = state.requiredLong("retryState.retryAt", subject),
                maxRetries = state.requiredInt("retrySpec.maxRetries", subject),
                minBackoff = state.requiredInt("retrySpec.minBackoff", subject),
                executionTimeout = state.requiredInt("retrySpec.executionTimeout", subject),
                recoverable = state.text("recoverable") ?: UNKNOWN,
                status = text("status"),
                deleted = node.optionalBoolean("deleted", subject),
            )
        }

        private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isString }?.stringValue()
    }
}

/** Why a PostgreSQL failure ledger cannot store [execution] (`\u0000` or an overlong index row); null when it can. */
internal fun CompensationPlan.unstorableReason(execution: NineXExecutionFailed): String? {
    if (keepsNul) return null
    execution.holdingNul()?.let { return it }
    val subscription = subscriptionOf(execution.function) ?: return null
    val target = aggregates[execution.aggregate]?.target ?: return null
    return execution.overlongLedgerRow(service, subscription, target)
}

/** How many unresolved 9.x executions of [function] failed on events of [aggregate]. */
internal data class NineXFailureGroup(val function: NineXFunction, val aggregate: NineXAggregate, val executions: Long)

/**
 * What the 9.x compensation service holds, for [MappingCheck]: its unresolved executions by function and aggregate
 * ([unresolved]), and how many are [resolved] (succeeded or skipped), which are history and not imported.
 */
internal data class NineXCompensationInventory(val unresolved: List<NineXFailureGroup>, val resolved: Long)

/**
 * The 9.x compensation service's failed executions. The MongoDB store is the only 9.x source:
 * [MongoNineXCompensationSource]. The calls block.
 */
internal interface NineXCompensationSource {
    fun inventory(): NineXCompensationInventory

    /** The store's identity, as [NineXEventSource.identity] (#9850): its executions' collection's UUID, by its name. */
    fun identity(): Map<String, String?>

    /** At most [limit] unresolved executions after the id [after] (from the first when null), in id order. */
    fun unresolved(after: String?, limit: Int): List<NineXExecutionFailed>

    /** The execution [id] whatever its status, resolved or not; null when the store has none of that id. */
    fun execution(id: String): NineXExecutionFailed?
}

/**
 * The executions of the 9.x compensation service's MongoDB [database] (its own database, `compensation_db` in its
 * distribution, not the application's): the snapshots of its `execution_failed` aggregate, which the 9.x service
 * keeps at every version and reads itself to find the executions due for a retry. The tool only reads it.
 */
internal class MongoNineXCompensationSource(database: MongoDatabase) : NineXCompensationSource {
    private val database: MongoDatabase = MongoDatabases.plainDocuments(database)
    private val collection get() = database.getCollection(COLLECTION)

    override fun identity(): Map<String, String?> =
        MongoIdentities.of(database, setOf(COLLECTION), "the MongoDB database ${database.name}")

    override fun inventory(): NineXCompensationInventory {
        val key = Document()
            .append("context", "$$STATE.function.contextName")
            .append("processor", "$$STATE.function.processorName")
            .append("name", "$$STATE.function.name")
            .append("aggregateContext", "$$STATE.eventId.aggregateId.contextName")
            .append("aggregate", "$$STATE.eventId.aggregateId.aggregateName")
        val groups = collection
            .aggregate(
                listOf(
                    Aggregates.match(UNRESOLVED),
                    Aggregates.group(key, Accumulators.sum(COUNT, 1), Accumulators.min(FIRST, "\$$ID")),
                ),
            )
            .map { group ->
                val id = group.get(ID, Document::class.java)
                fun text(field: String, path: String): String = id.textOrNull(field)?.takeIf { it.isNotBlank() }
                    ?: throw MigrationException("9.x execution ${group[FIRST]} has no text at $path.")
                NineXFailureGroup(
                    NineXFunction(
                        text("context", "function.contextName"),
                        text("processor", "function.processorName"),
                        text("name", "function.name"),
                    ),
                    NineXAggregate(
                        text("aggregateContext", "eventId.aggregateId.contextName"),
                        text("aggregate", "eventId.aggregateId.aggregateName"),
                    ),
                    (group.get(COUNT) as Number).toLong(),
                )
            }
            .toList()
            .sortedWith(compareBy({ it.function.toString() }, { it.aggregate.toString() }))
        val resolved = collection.countDocuments(Filters.and(COMPENSATION, Filters.nor(UNRESOLVED)))
        return NineXCompensationInventory(groups, resolved)
    }

    override fun unresolved(after: String?, limit: Int): List<NineXExecutionFailed> =
        collection.page(UNRESOLVED, after, limit) { it.toExecution() }

    override fun execution(id: String): NineXExecutionFailed? =
        collection.find(Filters.and(COMPENSATION, Filters.eq(ID, id))).first()?.toExecution()

    private fun Document.toExecution(): NineXExecutionFailed {
        val raw = get(ID)
        val id = raw as? String ?: throw MigrationException(
            "9.x execution ${bsonShown(raw)} has $ID ${bsonShown(raw)} (${raw?.javaClass?.simpleName ?: "null"}), " +
                "no text, as 9.x writes it; correct it in the 9.x store.",
        )
        return NineXExecutionFailed.parse(nodeOf(this, "9.x execution $id"))
    }

    companion object {
        /** The 9.x compensation service's snapshot collection of its `execution_failed` aggregate. */
        const val COLLECTION: String = "execution_failed_snapshot"

        /** The 9.x compensation service's bounded context. */
        const val CONTEXT: String = "compensation-service"
        private const val ID = "_id"
        private const val STATE = "state"
        private const val COUNT = "count"
        private const val FIRST = "first"
        private val COMPENSATION: Bson = Filters.eq("contextName", CONTEXT)
        private val UNRESOLVED: Bson = Filters.and(
            COMPENSATION,
            Filters.ne("deleted", true),
            Filters.ne("$STATE.status", NineXExecutionFailed.SUCCEEDED),
        )
    }
}
