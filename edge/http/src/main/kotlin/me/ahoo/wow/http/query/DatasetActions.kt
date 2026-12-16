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

package me.ahoo.wow.http.query

import com.fasterxml.jackson.annotation.JsonInclude
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.dataset.DatasetReferenceDeclaration
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.json.QueryJson
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.util.HexFormat

/**
 * One input property of a dataset row command's flat body: its [name], JSON Schema primitive [type] (`string`,
 * `number`, `integer`, or `boolean`), optional [format] (such as `int64`, `bigint`, `decimal` for exact numbers),
 * whether it is [required] and [nullable], optional [description], and fixed [options] for enumerations.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@ExperimentalWowApi
class DatasetCommandInput @InternalWowApi constructor(
    val name: String,
    val type: String,
    val required: Boolean,
    val nullable: Boolean = false,
    options: List<String>? = null,
    val description: String? = null,
    val format: String? = null,
) {
    val options: List<String>? = options?.let { java.util.List.copyOf(it) }

    init {
        require(name.isNotBlank()) { "Command input name must not be blank." }
        require(type.isNotBlank()) { "Command input type must not be blank." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetCommandInput && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "DatasetCommandInput(name=$name, type=$type, required=$required, nullable=$nullable, " +
            "options=$options, description=$description, format=$format)"

    private fun valueFields(): List<Any?> = listOf(name, type, required, nullable, options, description, format)

    companion object {
        @JvmStatic
        @JvmOverloads
        fun of(
            name: String,
            type: String,
            required: Boolean,
            nullable: Boolean = false,
            options: List<String>? = null,
            description: String? = null,
            format: String? = null,
        ): DatasetCommandInput = DatasetCommandInput(name, type, required, nullable, options, description, format)
    }
}

/** One command offered on the aggregate a dataset reference field points to. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@ExperimentalWowApi
class DatasetReferenceCommand @InternalWowApi constructor(
    val name: String,
    inputs: List<DatasetCommandInput>,
    val summary: String? = null,
    val description: String? = null,
    val dangerous: Boolean? = null,
) {
    val inputs: List<DatasetCommandInput> = java.util.List.copyOf(inputs)

    init {
        require(name.isNotBlank()) { "Reference command name must not be blank." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetReferenceCommand && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "DatasetReferenceCommand(name=$name, summary=$summary, description=$description, " +
            "dangerous=$dangerous, inputs=$inputs)"

    private fun valueFields(): List<Any?> = listOf(name, summary, description, dangerous, inputs)

    companion object {
        @JvmStatic
        @JvmOverloads
        fun of(
            name: String,
            inputs: List<DatasetCommandInput>,
            summary: String? = null,
            description: String? = null,
            dangerous: Boolean? = null,
        ): DatasetReferenceCommand = DatasetReferenceCommand(name, inputs, summary, description, dangerous)
    }
}

/**
 * One reference field of a dataset, the target aggregate ([context].[aggregate]) it points to, whether live state
 * preview is enabled on the relative subpath `GET {actionsPath}/{field}/state` ([statePreview]), and the [commands]
 * offered on it. Never carries an absolute `statePath`.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@ExperimentalWowApi
class DatasetReferenceField @InternalWowApi constructor(
    val field: String,
    val context: String,
    val aggregate: String,
    commands: List<DatasetReferenceCommand>,
    val label: String? = null,
    val tenantField: String? = null,
    val statePreview: Boolean = false,
) {
    val commands: List<DatasetReferenceCommand> = java.util.List.copyOf(commands)

    init {
        require(field.isNotBlank()) { "Reference field path must not be blank." }
        require(context.isNotBlank()) { "Reference context must not be blank." }
        require(aggregate.isNotBlank()) { "Reference aggregate must not be blank." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetReferenceField && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "DatasetReferenceField(field=$field, label=$label, context=$context, aggregate=$aggregate, " +
            "tenantField=$tenantField, statePreview=$statePreview, commands=$commands)"

    private fun valueFields(): List<Any?> =
        listOf(field, label, context, aggregate, tenantField, statePreview, commands)

    companion object {
        @JvmStatic
        @JvmOverloads
        fun of(
            field: String,
            context: String,
            aggregate: String,
            commands: List<DatasetReferenceCommand>,
            label: String? = null,
            tenantField: String? = null,
            statePreview: Boolean = false,
        ): DatasetReferenceField =
            DatasetReferenceField(field, context, aggregate, commands, label, tenantField, statePreview)
    }
}

/** What `GET {actionsPath}` answers: the reference fields of a dataset, their commands, and content [version]. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@ExperimentalWowApi
class DatasetReferenceActions @InternalWowApi constructor(
    val dataset: String,
    val version: String,
    fields: List<DatasetReferenceField>,
) {
    val fields: List<DatasetReferenceField> = java.util.List.copyOf(fields)

    init {
        require(dataset.isNotBlank()) { "Dataset name must not be blank." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetReferenceActions && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "DatasetReferenceActions(dataset=$dataset, version=$version, fields=$fields)"

    private fun valueFields(): List<Any?> = listOf(dataset, version, fields)

    companion object {
        /** Builds [DatasetReferenceActions] with a deterministic `sha256:` content [version]. */
        @JvmStatic
        fun of(dataset: String, fields: List<DatasetReferenceField>): DatasetReferenceActions {
            val base = DatasetReferenceActions(dataset, "", fields)
            val bytes = QueryJson.mapper.writeValueAsBytes(base)
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            return DatasetReferenceActions(dataset, "sha256:$digest", fields)
        }
    }
}

/** Identifies the target aggregate instance of a row action or live state preview. */
@ExperimentalWowApi
class DatasetActionTarget @InternalWowApi constructor(
    val id: String,
    val tenantId: String? = null,
) {
    init {
        require(id.isNotBlank()) { "Target aggregate id must not be blank." }
        require(tenantId == null || tenantId.isNotBlank()) { "Target tenantId must not be blank." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetActionTarget && id == other.id && tenantId == other.tenantId

    override fun hashCode(): Int = 31 * id.hashCode() + (tenantId?.hashCode() ?: 0)

    override fun toString(): String = "DatasetActionTarget(id=$id, tenantId=$tenantId)"

    companion object {
        @JvmStatic
        @JvmOverloads
        fun of(id: String, tenantId: String? = null): DatasetActionTarget = DatasetActionTarget(id, tenantId)
    }
}

/** One row-command invocation forwarded from `POST {actionsPath}/{field}/{command}`. */
@ExperimentalWowApi
class DatasetActionCall @InternalWowApi constructor(
    val caller: Caller?,
    val dataset: QueryDataset,
    val field: String,
    val command: String,
    val target: DatasetActionTarget,
    val body: ObjectNode,
    val requestId: String? = null,
    val wait: String? = null,
    val waitTimeout: String? = null,
    val ifMatch: String? = null,
)

/** One live state preview read forwarded from `GET {actionsPath}/{field}/state?id=&tenantId=`. */
@ExperimentalWowApi
class DatasetStatePreviewCall @InternalWowApi constructor(
    val caller: Caller?,
    val dataset: QueryDataset,
    val field: String,
    val target: DatasetActionTarget,
    val ifNoneMatch: String? = null,
)

/** Standard `Snapshot` payload and `ETag` answered by `GET {actionsPath}/{field}/state`. */
@ExperimentalWowApi
class DatasetStatePreview @InternalWowApi constructor(
    body: ByteArray,
    val eTag: String? = null,
    val notModified: Boolean = false,
) {
    val body: ByteArray = body.copyOf()

    companion object {
        @JvmStatic
        @JvmOverloads
        fun ok(body: ByteArray, eTag: String? = null): DatasetStatePreview =
            DatasetStatePreview(body, eTag, notModified = false)

        @JvmStatic
        fun notModified(eTag: String): DatasetStatePreview =
            DatasetStatePreview(ByteArray(0), eTag, notModified = true)
    }
}

/**
 * Optional provider of generic multi-aggregate row actions and relative live state preview for datasets served on
 * `GET {actionsPath}`, `POST {actionsPath}/{field}/{command}`, and `GET {actionsPath}/{field}/state`.
 */
@ExperimentalWowApi
interface DatasetActionsProvider {
    /** Whether [dataset] exposes row actions or live state preview (`DatasetEntry.actionsPath` is emitted when true). */
    fun hasActions(dataset: QueryDataset): Boolean

    /** Discovers the reference fields, commands, and `statePreview` capability of [dataset] for [caller]. */
    suspend fun actionsOf(dataset: QueryDataset, caller: Caller?): DatasetReferenceActions?

    /** Executes one offered row command; refuses `@InternalCommand` and non-offered commands fail-closed. */
    suspend fun send(call: DatasetActionCall): CommandResult

    /** Reads the live aggregate `Snapshot` for a `statePreview = true` reference field, or `null` when unavailable. */
    suspend fun readState(call: DatasetStatePreviewCall): DatasetStatePreview? = null

    companion object {
        /**
         * Builds a Manifest-driven [DatasetActionsProvider]: discovers `Reference` fields from each dataset's schema,
         * extracts flat non-internal non-creation commands from the owning context's [Manifest] (preserving
         * `CommandInput.format` for exact numbers), refuses `@InternalCommand` on send, and delegates execution and
         * optional live state preview to [sendCommand] and [readAggregateState].
         */
        @JvmStatic
        @JvmOverloads
        fun ofManifests(
            manifests: suspend (context: String, caller: Caller?) -> Manifest?,
            sendCommand: suspend (type: AggregateType, call: DatasetActionCall) -> CommandResult,
            statePreviewEnabled: (AggregateType) -> Boolean = { false },
            readAggregateState: (
                suspend (
                    type: AggregateType,
                    call: DatasetStatePreviewCall
                ) -> DatasetStatePreview?
            )? = null,
        ): DatasetActionsProvider = ManifestDatasetActionsProvider(
            manifests = manifests,
            sendCommand = sendCommand,
            statePreviewEnabled = statePreviewEnabled,
            readAggregateState = readAggregateState,
        )
    }
}

private class ManifestDatasetActionsProvider(
    private val manifests: suspend (context: String, caller: Caller?) -> Manifest?,
    private val sendCommand: suspend (type: AggregateType, call: DatasetActionCall) -> CommandResult,
    private val statePreviewEnabled: (AggregateType) -> Boolean,
    private val readAggregateState: (
        suspend (type: AggregateType, call: DatasetStatePreviewCall) -> DatasetStatePreview?
    )?,
) : DatasetActionsProvider {
    override fun hasActions(dataset: QueryDataset): Boolean = dataset.referenceFields().isNotEmpty()

    override suspend fun actionsOf(dataset: QueryDataset, caller: Caller?): DatasetReferenceActions? {
        val refs = dataset.referenceFields()
        if (refs.isEmpty()) return null
        val loaded = refs.map { it.context }.distinct().associateWith { loadManifest(it, caller) }
        val fields = refs.map { ref ->
            val commands = loaded[ref.context]?.let { offered(it, ref.type) }.orEmpty().map { (cmd, inputs) ->
                DatasetReferenceCommand(
                    name = cmd.name,
                    inputs = inputs,
                    summary = cmd.description,
                    description = cmd.description,
                )
            }
            DatasetReferenceField(
                field = ref.field,
                context = ref.context,
                aggregate = ref.aggregate,
                commands = commands,
                label = ref.label,
                tenantField = ref.tenantField,
                statePreview = readAggregateState != null && statePreviewEnabled(ref.type),
            )
        }
        return DatasetReferenceActions.of(dataset.name.toString(), fields)
    }

    override suspend fun send(call: DatasetActionCall): CommandResult {
        val ref: DatasetReferenceDeclaration = call.dataset.referenceFields().firstOrNull { it.field == call.field }
            ?: throw WowProblemException(
                FrameworkCodes.ROUTE_NOT_FOUND,
                STATUS_NOT_FOUND,
                RetryAdvice.NONE,
                null,
                "${call.field} is not a reference field of ${call.dataset.name}.",
            )
        val manifest = loadManifest(ref.context, call.caller) ?: throw unhandled(ref.type, call.command)
        val aggregate = aggregateOf(manifest, ref.type) ?: throw unhandled(ref.type, call.command)
        if (aggregate.commands.any { it.name == call.command && it.internal }) {
            throw WowProblemException(
                FrameworkCodes.COMMAND_UNHANDLED,
                STATUS_BAD_REQUEST,
                RetryAdvice.NONE,
                null,
                "${call.command} is an internal command of ${ref.type}: no row relays it.",
            )
        }
        if (offered(manifest, ref.type).none { it.first.name == call.command }) {
            throw unhandled(ref.type, call.command)
        }
        return sendCommand(ref.type, call)
    }

    override suspend fun readState(call: DatasetStatePreviewCall): DatasetStatePreview? {
        val reader = readAggregateState ?: return null
        val ref = call.dataset.referenceFields().firstOrNull { it.field == call.field } ?: return null
        if (!statePreviewEnabled(ref.type)) return null
        return reader(ref.type, call)
    }

    @Suppress("TooGenericExceptionCaught") // An unavailable peer Manifest offers no actions rather than failing list.
    private suspend fun loadManifest(context: String, caller: Caller?): Manifest? = try {
        manifests(context, caller)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logger.warn(failure) { "Manifest of [$context] could not be read: its dataset rows offer no actions now." }
        null
    }

    private fun unhandled(type: AggregateType, command: String) = WowProblemException(
        FrameworkCodes.COMMAND_UNHANDLED,
        STATUS_BAD_REQUEST,
        RetryAdvice.NONE,
        null,
        "$command is not an action offered on $type.",
    )

    private companion object {
        const val STATUS_BAD_REQUEST = 400
        const val STATUS_NOT_FOUND = 404
        val SCALARS = setOf("string", "number", "integer", "boolean")
        val logger = KotlinLogging.logger {}

        fun offered(manifest: Manifest, type: AggregateType): List<Pair<CommandManifest, List<DatasetCommandInput>>> {
            val aggregate = aggregateOf(manifest, type) ?: return emptyList()
            return aggregate.domainCommands
                .filter { it.creation == Creation.NONE && !it.mounted && !it.internal }
                .mapNotNull { command -> inputsOf(manifest, command.schema)?.let { command to it } }
        }

        fun aggregateOf(manifest: Manifest, type: AggregateType) =
            manifest.contexts.firstOrNull { it.name == type.context }
                ?.aggregates?.firstOrNull { it.name == type.name }

        fun inputsOf(manifest: Manifest, schema: String): List<DatasetCommandInput>? {
            if (!Manifest.isSchemaRef(schema)) return null
            val definition = manifest.defs[Manifest.schemaKey(schema)] as? Map<*, *> ?: return null
            if (definition["type"] != "object") return null
            val required = (definition["required"] as? List<*>).orEmpty().toSet()
            val properties = definition["properties"] as? Map<*, *> ?: return emptyList()
            return properties.filterValues { (it as? Map<*, *>)?.get("readOnly") != true }.map { (name, property) ->
                val spec = property as? Map<*, *> ?: return null
                val types = when (val type = spec["type"]) {
                    is String -> listOf(type)
                    is List<*> -> type.filterIsInstance<String>()
                    else -> return null
                }
                val scalar = types.filter { it != "null" }.singleOrNull()?.takeIf { it in SCALARS } ?: return null
                val options = (spec["enum"] as? List<*>)?.map { it.toString() }
                DatasetCommandInput(
                    name = name.toString(),
                    type = scalar,
                    required = name in required,
                    nullable = "null" in types,
                    options = options,
                    description = spec["description"] as? String,
                    format = spec["format"] as? String,
                )
            }
        }
    }
}
