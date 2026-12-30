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

package me.ahoo.wow.analytics.catalog.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetState
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.ErrorCode
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.RouteMethod
import me.ahoo.wow.api.annotation.ServiceRoute
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.wait
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.route.RouteRefusal
import me.ahoo.wow.client.NamedCommand
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SchemaProperties
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import tools.jackson.databind.node.ObjectNode

/** A command a dataset's row offers on the aggregate a field refers to: its name, what it says it does, its inputs. */
data class ReferenceCommand(val name: String, val description: String?, val inputs: List<CommandInput>)

/**
 * One input of a [ReferenceCommand]: a property of the command's body, its JSON [type] (`string`, `number`,
 * `integer` or `boolean`), its JSON Schema [format] when declared (such as `int64`, `bigint`, `decimal`), whether it
 * is [required] and may be [nullable], and the [options] of an enumeration.
 */
data class CommandInput(
    val name: String,
    val type: String,
    val required: Boolean,
    val nullable: Boolean = false,
    val options: List<String>? = null,
    val description: String? = null,
    val format: String? = null,
)

/** A REFERENCE field of a dataset, the aggregate it refers to, and the commands its rows offer on it. */
data class ReferenceField(
    val field: String,
    val context: String,
    val aggregate: String,
    val commands: List<ReferenceCommand>,
)

/** The reference actions of a served dataset, by field. */
data class ReferenceActions(val dataset: String, val fields: List<ReferenceField>)

/** The codes the reference actions refuse with, besides the framework's. */
object ReferenceActionErrors {
    @ErrorCode(description = "No dataset of the id is served.", status = 404)
    const val DATASET_NOT_SERVED: String = "analytics-catalog.dataset.not-served"

    @ErrorCode(description = "The field is no REFERENCE field of the dataset.", status = 404)
    const val NOT_A_REFERENCE: String = "analytics-catalog.dataset.not-a-reference"
}

/**
 * The actions of a dataset's rows on the aggregates they refer to: a console offers, on a
 * row, the commands of the aggregate a REFERENCE field holds the id of, and sends them here; the catalog sends each to
 * the owning service as the caller, so that service authorizes it as it would a direct call. The browser talks to
 * the catalog alone: no other service's URL, no CORS.
 *
 * - [actionsOf]: per REFERENCE field of the version a dataset serves, the commands the owning context's Manifest
 *   declares on the aggregate (read through the [manifests] of the peers [described] by their Manifest,
 *   `wow.peers.<context>.contract: manifest`) that create nothing, are not internal and take a flat body, whose
 *   properties are strings, numbers, booleans or enumerations: what a row's form can ask for. A context without such
 *   a client offers nothing, nor does one whose Manifest cannot be read now.
 * - [send]: a command [actionsOf] offers, sent through the caller's commands as a [NamedCommand] to the aggregate
 *   of the row's id, in the call's tenant, waiting with the default plan ([WaitPlan.DEFAULT]: until it is committed
 *   where the owning service is called in service mode, else until its snapshot holds the commit). An unknown dataset
 *   or field is 404 ([ReferenceActionErrors]), a command not offered or an undescribed context 400
 *   `wow.command.unhandled`: the relay is no open door. When the owning peer's Manifest cannot be read, the peer's own
 *   failure propagates instead of 400 `wow.command.unhandled`. An internal command of the owning service
 *   (`@InternalCommand`) is refused so whatever the rows offer: the relay reaches the owning service's internal port,
 *   where it is served, while a direct call of it is 404 on the public port. The owning service's refusal passes
 *   through, in its code, status and words.
 *
 * They are offered on the datasets this catalog node hosts (`catalogHosted = true`, the default of a distribution's
 * targets), the ones `/wow/dataset` answers on it: a dataset whose targets leave the catalog out has none here, and is
 * 404 as an unknown one is, though other nodes serve it.
 *
 * Before either reads anything of the dataset or of a peer it asks what the caller may know of the dataset ([reads],
 * which decides as the dataset's queries on this node do, by its visibility, its `ReadAuthorizer` and its
 * `DatasetPolicyResolver`, the last of which is not asked of a service caller): one the caller may not read is 404, as
 * an unknown one is; one whose queries are refused now is 409 `wow.query.dataset-unavailable`; and a field whose value
 * the caller may not see is no reference field to it. Which rows the caller reads is not asked: the id is the caller's
 * own word, and the owning service authorizes the command on it.
 *
 * Both are service routes of the context: [referenceActions] and [sendReferenceAction].
 */
class DatasetReferenceActions(
    private val datasets: suspend (String) -> DatasetState?,
    private val reads: DatasetReads,
    private val manifests: suspend (context: String, caller: Caller) -> Manifest,
    private val described: () -> Set<String>,
    private val observer: Observer = Observer.NONE,
) {
    /** The commands each REFERENCE field of the served [dataset] offers on its rows, as the caller may see them. */
    @ServiceRoute(
        method = RouteMethod.GET,
        path = "datasets/{dataset}/reference-actions",
        errors = [ReferenceActionErrors.DATASET_NOT_SERVED, FrameworkCodes.QUERY_DATASET_UNAVAILABLE],
    )
    suspend fun referenceActions(call: RouteCall, dataset: String): ReferenceActions =
        actionsOf(dataset, call.caller)
            ?: throw RouteRefusal(ReferenceActionErrors.DATASET_NOT_SERVED, "No dataset $dataset is served.")

    /**
     * One of the commands the row's [field] offers, sent with [body] to the aggregate [id] it refers to, as the
     * caller: the owning service's result, or its refusal as it answered it.
     */
    @ServiceRoute(
        method = RouteMethod.POST,
        path = "datasets/{dataset}/rows/{field}/{id}/{command}",
        name = "sendReferenceAction",
        errors = [
            ReferenceActionErrors.DATASET_NOT_SERVED,
            ReferenceActionErrors.NOT_A_REFERENCE,
            FrameworkCodes.QUERY_DATASET_UNAVAILABLE,
        ],
    )
    suspend fun sendReferenceAction(
        call: RouteCall,
        dataset: String,
        field: String,
        id: String,
        command: String,
        body: ObjectNode,
    ): CommandResult = send(dataset, field, id, command, body, call.caller, call.commands)

    /** The reference actions of [dataset] for [caller], or null when no dataset of that id is served to it. */
    suspend fun actionsOf(dataset: String, caller: Caller): ReferenceActions? {
        val fields = referencesOf(dataset, caller) ?: return null
        val read = fields.values.map { it.context }.distinct().associateWith { manifestOf(it, caller) }
        return ReferenceActions(
            dataset,
            fields.map { (field, reference) ->
                ReferenceField(
                    field,
                    reference.context,
                    reference.aggregate,
                    read[reference.context]?.let { offered(it, reference) }.orEmpty().map { (command, inputs) ->
                        ReferenceCommand(command.name, command.description, inputs)
                    },
                )
            },
        )
    }

    /** Sends [command] with [body] through [commands] to the aggregate [id] of [field] of [dataset] refers to, as [caller]. */
    @Suppress(
        "TooGenericExceptionCaught", // The owning service's answers pass through; any other failure as it is.
    )
    suspend fun send(
        dataset: String,
        field: String,
        id: String,
        command: String,
        body: ObjectNode,
        caller: Caller,
        commands: CommandClient,
    ): CommandResult {
        val (reference, manifest) = offeredOf(dataset, field, command, caller)
        val type = AggregateType(reference.context, reference.aggregate)
        return try {
            commands.of(caller).wait(NamedCommand("$type.$command", body), id) {
                type(type)
                wait(WaitPlan.DEFAULT)
            }
        } catch (failure: RuntimeException) {
            throw refusalOf(failure, manifest)
        }
    }

    /**
     * The owning service's answer [failure] passed through, in its code, status and words: a rejection as the problem
     * the owning service answers it with; any other failure as it is.
     */
    private fun refusalOf(failure: RuntimeException, manifest: Manifest): RuntimeException = when (failure) {
        is CommandRejectedException -> WowProblemException(
            failure.code,
            statusOf(manifest, failure.code),
            RetryAdvice.NONE,
            null,
            failure.error.message,
            failure.result,
        )

        else -> failure
    }

    /**
     * The aggregate [field] of [dataset] refers to and its context's Manifest, once that Manifest declares [command]
     * among those a row offers; else the refusal: 404 for a dataset or field unknown to [caller], 400 for an undescribed
     * context or a command not offered, or the peer's own failure when its Manifest cannot be read.
     */
    private suspend fun offeredOf(
        dataset: String,
        field: String,
        command: String,
        caller: Caller,
    ): Pair<DatasetReference, Manifest> {
        val reference = referenceOf(dataset, field, caller)
        if (reference.context !in described()) throw unhandled(reference, command)
        val manifest = manifests(reference.context, caller)
        refusalOf(manifest, reference, command)?.let { throw it }
        return reference to manifest
    }

    /** The aggregate [field] of [dataset] refers to; else 404, for a dataset or field unknown to [caller]. */
    private suspend fun referenceOf(dataset: String, field: String, caller: Caller): DatasetReference {
        val fields = referencesOf(dataset, caller)
        return fields?.get(field) ?: throw if (fields == null) {
            RouteRefusal(ReferenceActionErrors.DATASET_NOT_SERVED, "No dataset $dataset is served.")
        } else {
            RouteRefusal(ReferenceActionErrors.NOT_A_REFERENCE, "$field is no reference field of $dataset.")
        }
    }

    /**
     * The REFERENCE fields of the version [dataset] serves whose values [caller] may see, by name; null when it serves
     * none to [caller]. What the caller may know is asked first: until then the dataset is not read.
     */
    private suspend fun referencesOf(dataset: String, caller: Caller): Map<String, DatasetReference>? {
        val denied = when (val read = reads.of(dataset, caller)) {
            DatasetRead.Refused -> return null
            is DatasetRead.Unavailable -> throw WowProblemException(
                FrameworkCodes.QUERY_DATASET_UNAVAILABLE,
                UNAVAILABLE_STATUS,
                RetryAdvice.NONE,
                null,
                read.reason,
            )
            is DatasetRead.Readable -> read.denied
        }
        val artifact = datasets(dataset)?.takeIf { it.exists }?.serving() ?: return null
        return artifact.fields.filter { it.name !in denied }
            .mapNotNull { field -> field.reference?.let { field.name to it } }
            .toMap()
    }

    @OptIn(InternalWowApi::class)
    @Suppress("TooGenericExceptionCaught") // A peer that cannot answer now offers nothing; the listing still answers.
    private suspend fun manifestOf(context: String, caller: Caller): Manifest? {
        if (context !in described()) return null
        return try {
            manifests(context, caller)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
            observer.observed(NodeStepFailed.of(NodeStepFailed.Step.PEER_MANIFEST, context, failure))
            // No throwable: its messages may quote what the peer answered (#11209).
            val reason = when (failure) {
                is WowProblemException -> "${failure.code}, HTTP ${failure.status}"
                else -> failure.javaClass.name
            }
            logger.warn { "The Manifest of $context could not be read ($reason): its rows offer no actions now." }
            null
        }
    }

    /**
     * Why the relay sends [command] to no aggregate of [reference] in [manifest], or null when a row offers it. An
     * internal command is refused at the relay itself, not only left out of what the rows offer (#6925).
     */
    private fun refusalOf(manifest: Manifest, reference: DatasetReference, command: String): RouteRefusal? = when {
        aggregateOf(manifest, reference)?.commands?.any { it.name == command && it.internal } == true -> RouteRefusal(
            FrameworkCodes.COMMAND_UNHANDLED,
            "$command is an internal command of ${reference.context}.${reference.aggregate}: no row relays it.",
        )
        offered(manifest, reference).none { it.first.name == command } -> unhandled(reference, command)
        else -> null
    }

    private fun unhandled(reference: DatasetReference, command: String) = RouteRefusal(
        FrameworkCodes.COMMAND_UNHANDLED,
        "$command is no action the rows offer on ${reference.context}.${reference.aggregate}.",
    )

    companion object {
        private val logger = KotlinLogging.logger {}

        /** What a query of an unavailable dataset is answered with. */
        private const val UNAVAILABLE_STATUS = 409

        /**
         * The commands of [reference]'s aggregate in [manifest] a row offers, with their inputs: those that create
         * nothing, are no mounted, system or internal command and take a flat body. An internal command
         * (`@InternalCommand`) is the owning service's own, which its public port answers 404.
         */
        fun offered(manifest: Manifest, reference: DatasetReference): List<Pair<CommandManifest, List<CommandInput>>> {
            val aggregate = aggregateOf(manifest, reference) ?: return emptyList()
            return aggregate.domainCommands
                .filter { it.creation == Creation.NONE && !it.mounted && !it.internal }
                .mapNotNull { command -> inputsOf(manifest, command.schema)?.let { command to it } }
        }

        /** The aggregate [reference] names in [manifest], or null when its context does not declare it. */
        private fun aggregateOf(manifest: Manifest, reference: DatasetReference) =
            manifest.contexts.firstOrNull { it.name == reference.context }
                ?.aggregates?.firstOrNull { it.name == reference.aggregate }

        /**
         * The inputs of the body [schema] names, or null when it is not flat: each property a scalar, however the
         * schema spells it ([SchemaProperties]). A read-only property, a computed one the service writes and never
         * reads, is no input: the form offers no field for it, required or not.
         */
        @OptIn(InternalWowApi::class)
        fun inputsOf(manifest: Manifest, schema: String): List<CommandInput>? {
            if (!Manifest.isSchemaRef(schema)) return null
            val definition = manifest.defs[Manifest.schemaKey(schema)] as? Map<*, *> ?: return null
            val properties = SchemaProperties.of(definition, manifest.defs) ?: return null
            return properties.filterNot { it.readOnly }.map { property ->
                CommandInput(
                    name = property.name,
                    type = property.scalar ?: return null,
                    required = property.required,
                    nullable = property.nullable,
                    options = property.values?.map { it.toString() },
                    description = property["description"] as? String,
                    format = property["format"] as? String,
                )
            }
        }

        /** The HTTP status [code] is answered with: as [manifest] or the framework declares it, else a rejection's. */
        fun statusOf(manifest: Manifest, code: String): Int =
            (manifest.errors + manifest.contexts.flatMap { it.errors } + FrameworkErrors.ALL)
                .firstOrNull { it.code == code }?.status ?: FrameworkErrors.DOMAIN_REJECTION_STATUS
    }
}
