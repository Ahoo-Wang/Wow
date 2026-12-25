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

package me.ahoo.wow.openapi

import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.openapi.Json.array
import me.ahoo.wow.openapi.Json.closedObject
import me.ahoo.wow.openapi.Json.experimental
import me.ahoo.wow.openapi.Json.nullable
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.Json.type
import me.ahoo.wow.openapi.OperationParts.POST
import me.ahoo.wow.openapi.OperationParts.json
import me.ahoo.wow.openapi.WowHttpContract as Http

/**
 * The OpenAPI operations of the operator's routes under `/wow/ops` (`wow.http.ops.enabled=true`):
 * schedule triggers, parked entry management, subscription inspection, and unplanned query index cleanup. A route
 * refuses a member of its body it does not take, so every request schema is closed ([closedObject]); it refuses
 * `Wow-Scope` too, which no operation lists.
 */
internal class OpsOperations(private val errors: ErrorResponses) {
    fun addTo(add: (method: String, path: String, operation: Map<String, Any?>, scoped: Boolean) -> Unit) {
        addSchedules(add)
        addParked(add)
        add(
            GET,
            Http.OPS_SUBSCRIPTIONS_PATH,
            ops(
                operationId = "wow.ops.subscriptions",
                summary = "Inspect the node's subscriptions and orphaned checkpoints.",
                responses = ok(subscriptionsResponseSchema()) +
                    errors.of("ops.subscriptions", ErrorResponses.OPS_SUBSCRIPTIONS, unexpected = true),
            ),
            false,
        )
        add(
            POST,
            "${Http.OPS_QUERY_INDEXES_PATH}/drop-unplanned",
            ops(
                operationId = "wow.ops.queryIndexes.dropUnplanned",
                summary = "Drop unplanned managed query indexes of an aggregate type.",
                requestBody = requiredBody(
                    closedObject(
                        properties = mapOf("aggregate" to stringSchema("Aggregate type as <context>.<aggregate>.")),
                        required = listOf("aggregate"),
                    ),
                ),
                responses = ok(
                    objectSchema(
                        properties = mapOf("dropped" to array(type("string"))),
                        required = listOf("dropped"),
                    ),
                ) + errors.of(
                    "ops.queryIndexes",
                    ErrorResponses.OPS_QUERY_INDEXES,
                    body = true,
                    unexpected = true,
                    notFound = true,
                ),
            ),
            false,
        )
    }

    private fun addSchedules(add: (String, String, Map<String, Any?>, Boolean) -> Unit) {
        val scheduleErrors = errors.of(
            "ops.schedules",
            ErrorResponses.OPS_BODY,
            body = true,
            unexpected = true,
            notFound = true,
        )
        add(
            POST,
            "${Http.OPS_SCHEDULES_PATH}/run-job",
            ops(
                operationId = "wow.ops.schedules.runJob",
                summary = "Run an @OnSchedule job once immediately.",
                requestBody = requiredBody(runJobRequestSchema()),
                responses = ok(runJobResponseSchema()) + scheduleErrors,
            ),
            false,
        )
        add(
            POST,
            "${Http.OPS_SCHEDULES_PATH}/fire-timer",
            ops(
                operationId = "wow.ops.schedules.fireTimer",
                summary = "Immediately claim, fire, and settle an aggregate's pending timer.",
                requestBody = requiredBody(fireTimerRequestSchema()),
                responses = ok(fireTimerResponseSchema()) + scheduleErrors,
            ),
            false,
        )
    }

    private fun addParked(add: (String, String, Map<String, Any?>, Boolean) -> Unit) {
        addParkedReads(add)
        val parkedActionErrors = errors.of(
            "ops.parked.action",
            ErrorResponses.OPS_PARKED_ACTION,
            body = true,
            unexpected = true,
            notFound = true,
        )
        addParkedRetrySkip(add, parkedActionErrors)
        addParkedUpdates(add, parkedActionErrors)
    }

    private fun addParkedReads(add: (String, String, Map<String, Any?>, Boolean) -> Unit) {
        val parkedListErrors = errors.of("ops.parked.list", ErrorResponses.OPS_BODY, body = true, unexpected = true)
        val parkedEntryErrors = errors.of(
            "ops.parked.entry",
            ErrorResponses.OPS_BODY,
            body = true,
            unexpected = true,
            notFound = true,
        )
        add(
            POST,
            "${Http.OPS_PARKED_PATH}/list",
            ops(
                operationId = "wow.ops.parked.list",
                summary = "List parked entries for the caller's reachable tenants.",
                requestBody = optionalBody(
                    closedObject(
                        properties = mapOf(
                            "subscription" to stringSchema("Filter by subscription key (<context>.<name>)."),
                            "after" to stringSchema("Cursor from a previous page's next token."),
                            "limit" to obj("type" to "integer", "minimum" to 1, "maximum" to Http.MAX_PARKED_LIST_LIMIT),
                        ),
                    ),
                ),
                responses = ok(
                    objectSchema(
                        properties = mapOf(
                            "entries" to array(type("object")),
                            "next" to nullable(type("string")),
                        ),
                        required = listOf("entries"),
                    ),
                ) + parkedListErrors,
            ),
            false,
        )
        add(
            POST,
            "${Http.OPS_PARKED_PATH}/entry",
            ops(
                operationId = "wow.ops.parked.entry",
                summary = "Inspect a single parked entry.",
                requestBody = requiredBody(parkedKeySchema()),
                responses = ok(type("object")) + parkedEntryErrors,
            ),
            false,
        )
    }

    private fun addParkedRetrySkip(
        add: (String, String, Map<String, Any?>, Boolean) -> Unit,
        parkedActionErrors: Map<String, Any?>,
    ) {
        val actionResponses = mapOf(
            "200" to obj("description" to "OK.", "content" to json(parkedOutcomeSchema())),
            "202" to obj("description" to "Accepted for partition owner.", "content" to json(parkedOutcomeSchema())),
        ) + parkedActionErrors
        add(
            POST,
            "${Http.OPS_PARKED_PATH}/retry",
            ops(
                operationId = "wow.ops.parked.retry",
                summary = "Retry a parked entry.",
                requestBody = requiredBody(parkedKeySchema(extra = mapOf("failedAt" to epochMillisSchema()))),
                responses = actionResponses,
            ),
            false,
        )
        add(
            POST,
            "${Http.OPS_PARKED_PATH}/skip",
            ops(
                operationId = "wow.ops.parked.skip",
                summary = "Skip a parked entry.",
                requestBody = requiredBody(
                    parkedKeySchema(
                        extra = mapOf("failedAt" to epochMillisSchema()),
                        extraRequired = listOf("failedAt")
                    ),
                ),
                responses = actionResponses,
            ),
            false,
        )
    }

    private fun addParkedUpdates(
        add: (String, String, Map<String, Any?>, Boolean) -> Unit,
        parkedActionErrors: Map<String, Any?>,
    ) {
        add(
            POST,
            "${Http.OPS_PARKED_PATH}/mark-recoverable",
            ops(
                operationId = "wow.ops.parked.markRecoverable",
                summary = "Mark a parked entry's recoverability.",
                requestBody = requiredBody(
                    parkedKeySchema(
                        extra = mapOf(
                            "failedAt" to epochMillisSchema(),
                            "recoverable" to obj(
                                "type" to "string",
                                "enum" to listOf(
                                    Recoverable.RECOVERABLE,
                                    Recoverable.UNRECOVERABLE,
                                    Recoverable.UNKNOWN,
                                ).map(WireNames::of),
                            ),
                        ),
                        extraRequired = listOf("recoverable"),
                    ),
                ),
                responses = ok(type("object")) + parkedActionErrors,
            ),
            false,
        )
        add(
            POST,
            "${Http.OPS_PARKED_PATH}/apply-retry-spec",
            ops(
                operationId = "wow.ops.parked.applyRetrySpec",
                summary = "Update retry policy parameters on a parked entry.",
                requestBody = requiredBody(
                    parkedKeySchema(
                        extra = mapOf(
                            "failedAt" to epochMillisSchema(),
                            "maxRetries" to obj("type" to "integer", "minimum" to 0),
                            "initialBackoff" to stringSchema("Duration string (e.g. 1m, PT1M)."),
                            "claimTtl" to stringSchema("Duration string (e.g. 2m, PT2M)."),
                        ),
                    ),
                ),
                responses = ok(type("object")) + parkedActionErrors,
            ),
            false,
        )
    }

    private fun ops(
        operationId: String,
        summary: String,
        requestBody: Map<String, Any?>? = null,
        responses: Map<String, Any?>,
    ): Map<String, Any?> = experimental(
        obj(
            "tags" to listOf(ManifestOpenApi.OPS_TAG),
            "summary" to summary,
            "operationId" to operationId,
            "requestBody" to requestBody,
            "responses" to responses,
        ),
    )

    private fun requiredBody(schema: Map<String, Any?>): Map<String, Any?> =
        obj("required" to true, "content" to json(schema))

    private fun optionalBody(schema: Map<String, Any?>): Map<String, Any?> =
        obj("required" to false, "content" to json(schema))

    private fun ok(schema: Map<String, Any?>): Map<String, Any?> =
        mapOf("200" to obj("description" to "OK.", "content" to json(schema)))

    private fun runJobRequestSchema(): Map<String, Any?> = closedObject(
        properties = mapOf(
            "context" to stringSchema("Bounded context name."),
            "job" to stringSchema("Scheduled job name."),
            "tenantId" to stringSchema("Target tenant id (optional)."),
            "aggregateIds" to obj("type" to "array", "minItems" to 1, "items" to obj("type" to "string", "minLength" to 1)),
            "partition" to obj("type" to "integer", "minimum" to 0),
            "now" to obj("type" to "string", "format" to "date-time"),
        ),
        required = listOf("context", "job"),
    )

    private fun runJobResponseSchema(): Map<String, Any?> = objectSchema(
        properties = mapOf(
            // No shared wire enum in :api/:manifest (owned by :http's schedule ops response).
            "status" to obj(
                "type" to "string",
                "enum" to listOf("executed", "dispatched", "no-work", "disabled", "in-progress", "failed"),
                "description" to "Run outcome: 'executed' or 'no-work' for synchronous in-process runs; " +
                    "'dispatched' when a due slot committed its own TickJob under the slot's id for every bound " +
                    "subscription to handle (with retry, parking, and regular-tick deduplication); 'in-progress' " +
                    "when another run or prior tick is active; 'disabled' or 'failed' otherwise.",
            ),
            "context" to type("string"),
            "job" to type("string"),
            "tenantId" to nullable(type("string")),
            "now" to obj("type" to "string", "format" to "date-time"),
            "filteredOut" to type("integer"),
            "reason" to type("string"),
            "commands" to obj(
                "type" to "array",
                "items" to triggeredCommandSchema(),
                "description" to "Settled TickJob command(s) for dispatched due-slot runs, and/or synchronously " +
                    "executed derived commands for in-process runs.",
            ),
        ),
        required = listOf("status", "context", "job", "now", "filteredOut", "commands"),
    )

    private fun fireTimerRequestSchema(): Map<String, Any?> = closedObject(
        properties = mapOf(
            "context" to stringSchema("Bounded context name."),
            "aggregate" to stringSchema("Aggregate name."),
            "id" to stringSchema("Aggregate instance id."),
            "key" to stringSchema("Pending timer key."),
            "tenantId" to stringSchema("Target tenant id (defaults to caller's tenant)."),
            "now" to obj("type" to "string", "format" to "date-time"),
        ),
        required = listOf("context", "aggregate", "id", "key"),
    )

    private fun fireTimerResponseSchema(): Map<String, Any?> = objectSchema(
        properties = mapOf(
            "status" to type("string"),
            "aggregate" to aggregateRefSchema(),
            "key" to type("string"),
            "timerId" to type("string"),
            "timerStatus" to type("string"),
            "now" to obj("type" to "string", "format" to "date-time"),
            "reason" to type("string"),
            "commands" to array(triggeredCommandSchema()),
        ),
        required = listOf("status", "aggregate", "key", "now", "commands"),
    )

    private fun triggeredCommandSchema(): Map<String, Any?> = objectSchema(
        properties = mapOf(
            "commandId" to type("string"),
            "commandType" to type("string"),
            "aggregate" to aggregateRefSchema(),
            "status" to type("string"),
            "version" to type("integer"),
            "error" to objectSchema(
                properties = mapOf(
                    "code" to type("string"),
                    "message" to type("string"),
                    "violations" to array(type("object")),
                ),
                required = listOf("code", "message"),
            ),
        ),
        required = listOf("commandId", "commandType", "aggregate", "status"),
    )

    private fun aggregateRefSchema(): Map<String, Any?> = objectSchema(
        properties = mapOf(
            "context" to type("string"),
            "name" to type("string"),
            "tenantId" to type("string"),
            "id" to type("string"),
        ),
        required = listOf("context", "name", "tenantId", "id"),
    )

    private fun parkedKeySchema(
        extra: Map<String, Map<String, Any?>> = emptyMap(),
        extraRequired: List<String> = emptyList(),
    ): Map<String, Any?> = closedObject(
        properties = mapOf(
            "subscription" to stringSchema("Subscription key (<context>.<name>)."),
            "context" to stringSchema("Bounded context name."),
            "aggregate" to stringSchema("Aggregate name."),
            "tenantId" to stringSchema("Tenant id."),
            "id" to stringSchema("Aggregate instance id."),
        ) + extra,
        required = listOf("subscription", "context", "aggregate", "tenantId", "id") + extraRequired,
    )

    private fun parkedOutcomeSchema(): Map<String, Any?> = objectSchema(
        properties = mapOf(
            // No shared wire enum in :api/:manifest (owned by :http's parked ops response).
            "outcome" to obj("type" to "string", "enum" to listOf("resolved", "parked", "requested")),
            "entry" to type("object"),
        ),
        required = listOf("outcome"),
    )

    private fun subscriptionsResponseSchema(): Map<String, Any?> = objectSchema(
        properties = mapOf(
            "node" to type("string"),
            "subscriptions" to array(type("object")),
            "orphans" to array(type("object")),
        ),
        required = listOf("node", "subscriptions", "orphans"),
    )

    private fun objectSchema(
        properties: Map<String, Map<String, Any?>>,
        required: List<String> = emptyList(),
    ): Map<String, Any?> = obj(
        "type" to "object",
        "properties" to properties,
        "required" to required.takeIf { it.isNotEmpty() },
    )

    private fun stringSchema(description: String): Map<String, Any?> =
        obj("type" to "string", "description" to description)

    private fun epochMillisSchema(): Map<String, Any?> =
        obj("type" to "integer", "format" to "int64", "description" to "Epoch milliseconds of the parked failure.")

    private companion object {
        const val GET = "GET"
    }
}
