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

package me.ahoo.wow.client

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.DatasetQueries
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.PublicRoutes
import me.ahoo.wow.spi.id.GlobalIdGenerator
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

private const val FORBIDDEN_PATH_CHARS = "?#\\"

/** A `.` or `..` segment, its dots percent-encoded or not, with or without `;` matrix parameters. */
private val DOT_SEGMENT = Regex("""/(?:\.|%2e){1,2}(?:[/;]|$)""", RegexOption.IGNORE_CASE)

/** What [isSameOriginPath] asks, as a refusal words it: the refused value itself is never repeated. */
private const val SAME_ORIGIN_PATH_RULE =
    "a same-origin path: it starts with a single '/', without a '.' or '..' segment (percent-encoded or with matrix " +
        "parameters included), '://', '?', '#', '\\', whitespace or a control character"

/**
 * Whether [path] stays on the origin it is read against: a request to it carries the caller's credentials, so it may
 * neither name a host of its own nor lead out of itself. The console relay and the TypeScript clients hold the same
 * rule; the shared table `same-origin-paths.json` keeps them equal.
 */
private fun isSameOriginPath(path: String): Boolean =
    path.startsWith("/") &&
        !path.startsWith("//") &&
        !path.contains("://") &&
        path.none { it in FORBIDDEN_PATH_CHARS || it.isWhitespace() || it.isISOControl() } &&
        !DOT_SEGMENT.containsMatchIn(path)

/**
 * One dataset entry returned by `GET /wow/dataset`: its `{context}.{dataset}` [name], human [title], authoritative
 * query route [path], and optional metadata ([description], [version], [tags]).
 *
 * The [path] stays on the peer's own origin: it starts with a single `/`, and one with a `.` or `..` segment, `://`,
 * `?`, `#`, `\`, whitespace or a control character is refused.
 */
class DatasetEntry @InternalWowApi constructor(
    val name: String,
    val context: String,
    val dataset: String,
    val title: String? = null,
    val path: String,
    val description: String? = null,
    val version: String? = null,
    tags: List<String> = emptyList(),
) {
    /** Labels classifying this dataset for discovery (`?tag=`). */
    val tags: List<String> = tags.toList()

    /** This entry's validated [DatasetName]. */
    val datasetName: DatasetName get() = DatasetName.of(context, dataset)

    init {
        require(name.isNotBlank()) { "DatasetEntry.name must not be blank." }
        require(context.isNotBlank()) { "DatasetEntry.context must not be blank." }
        require(dataset.isNotBlank()) { "DatasetEntry.dataset must not be blank." }
        require(isSameOriginPath(path)) { "DatasetEntry.path must be $SAME_ORIGIN_PATH_RULE." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetEntry && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "DatasetEntry(name=$name, context=$context, dataset=$dataset, title=$title, path=$path, " +
            "description=$description, version=$version, tags=$tags)"

    private fun valueFields(): List<Any?> =
        listOf(name, context, dataset, title, path, description, version, tags)

    companion object {
        /** Builds a [DatasetEntry] from the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(
            name: String,
            context: String,
            dataset: String,
            title: String? = null,
            path: String,
            description: String? = null,
            version: String? = null,
            tags: List<String> = emptyList(),
        ): DatasetEntry = DatasetEntry(name, context, dataset, title, path, description, version, tags)
    }
}

/**
 * What `GET /wow/dataset` answers: the [datasets] the caller sees, and whose are [missing] among them.
 */
class DatasetList @InternalWowApi constructor(
    datasets: List<DatasetEntry>,
    missing: List<String>,
) {
    /** The datasets the caller sees. */
    val datasets: List<DatasetEntry> = datasets.toList()

    /**
     * The upstreams of a federated Dataset BFF that gave it no listing, by their names there: their datasets may exist,
     * and are not in [datasets]. Empty when the listing is whole, as a service's own always is. An upstream that refused
     * the caller is not named.
     */
    val missing: List<String> = missing.toList()

    override fun equals(other: Any?): Boolean =
        this === other || other is DatasetList && datasets == other.datasets && missing == other.missing

    override fun hashCode(): Int = listOf(datasets, missing).hashCode()

    override fun toString(): String = "DatasetList(datasets=$datasets, missing=$missing)"

    companion object {
        /** Builds a [DatasetList] from the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(datasets: List<DatasetEntry>, missing: List<String> = emptyList()): DatasetList =
            DatasetList(datasets, missing)
    }
}

/**
 * Discovers, describes, and queries datasets served by one peer (or a federated Dataset BFF) over HTTP, forwarding the
 * client's caller identity in [ClientMode.User] or [ClientMode.Service].
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], so members may
 * be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface DatasetDirectory {
    /**
     * Lists the datasets visible and describable to the caller, optionally filtered by [tag], and names the upstreams a
     * federated Dataset BFF could not list ([DatasetList.missing]). When it could list none, this fails with
     * `wow.peer.unavailable`, or with the refusal of an upstream that refused the caller.
     */
    suspend fun list(tag: String? = null): DatasetList

    /** Reads the capability descriptor JSON of [name] at `/wow/dataset/{context}/{dataset}/query`. */
    suspend fun describe(name: DatasetName): ObjectNode

    /** Reads the capability descriptor JSON of [entry] at its authoritative [DatasetEntry.path]. */
    suspend fun describe(entry: DatasetEntry): ObjectNode

    /** Returns typed [DatasetQueries] targeting [entry]'s authoritative [DatasetEntry.path] on this peer. */
    fun <R : Any> queries(entry: DatasetEntry, rowType: Class<R>): DatasetQueries<R>

    /** Returns typed [DatasetQueries] targeting `/wow/dataset/{context}/{dataset}/query` on this peer. */
    fun <R : Any> queries(name: DatasetName, rowType: Class<R>): DatasetQueries<R>
}

/** Typed [DatasetQueries] targeting [entry]'s authoritative [DatasetEntry.path]; see [DatasetDirectory.queries]. */
inline fun <reified R : Any> DatasetDirectory.queries(entry: DatasetEntry): DatasetQueries<R> =
    queries(entry, R::class.java)

/** Typed [DatasetQueries] targeting [name] on this peer; see [DatasetDirectory.queries]. */
inline fun <reified R : Any> DatasetDirectory.queries(name: DatasetName): DatasetQueries<R> =
    queries(name, R::class.java)

@OptIn(InternalWowApi::class)
internal class HttpDatasetDirectory(
    private val peer: String,
    private val caller: Caller,
    private val target: TargetScope?,
    private val transport: HttpTransport,
    private val queryApi: HttpQueryApi,
    private val ids: GlobalIdGenerator,
) : DatasetDirectory {
    init {
        requireUse(peer.isNotBlank()) { "A dataset peer name must not be blank." }
    }

    override suspend fun list(tag: String?): DatasetList {
        val path = tag?.takeIf { it.isNotBlank() }?.let { "$DATASETS_PATH?tag=${HttpTransport.encode(it)}" }
            ?: DATASETS_PATH
        val what = "Listing datasets on $peer"
        val root = getJsonObject(path, what)
        val items = root[DATASETS] as? ArrayNode
            ?: throw invalidPayload("$what expected a JSON array '$DATASETS'.")
        return DatasetList(items.iterator().asSequence().map(::parseEntry).toList(), strings(root, MISSING, what))
    }

    override suspend fun describe(name: DatasetName): ObjectNode =
        describePath(HttpQueryApi.datasetPath(name.context, name.name), "Describing dataset $name on $peer")

    override suspend fun describe(entry: DatasetEntry): ObjectNode =
        describePath(entry.path, "Describing dataset ${entry.name} on $peer")

    override fun <R : Any> queries(entry: DatasetEntry, rowType: Class<R>): DatasetQueries<R> =
        queryApi.datasetRows(peer, entry.datasetName, entry.path, caller, target, rowType)

    override fun <R : Any> queries(name: DatasetName, rowType: Class<R>): DatasetQueries<R> =
        queryApi.datasetRows(peer, name, HttpQueryApi.datasetPath(name.context, name.name), caller, target, rowType)

    private suspend fun describePath(path: String, what: String): ObjectNode = getJsonObject(path, what)

    private suspend fun getJsonObject(path: String, what: String): ObjectNode {
        val request = PeerRequest(
            context = peer,
            path = path,
            caller = caller,
            call = rootCall(),
            headers = headers(),
            method = "GET",
        )
        val bytes = when (val answer = transport.exchange(request, Exchange.QUERY)) {
            is Answer.Ok -> answer.value
            is Answer.Problem -> throw answer.problem.exception(what)
        }
        return parseJsonObject(bytes, what)
    }

    private fun parseJsonObject(bytes: ByteArray, what: String): ObjectNode {
        val tree = try {
            ClientJson.mapper.readTree(bytes)
        } catch (invalid: JacksonException) {
            throw invalidPayload("$what received malformed JSON.", invalid)
        }
        return tree as? ObjectNode
            ?: throw invalidPayload("$what expected a JSON object, got ${tree.nodeType.name.lowercase()}.")
    }

    private fun rootCall(): CallWire? =
        (transport.mode as? ClientMode.Service)?.let { caller.rootOf(ids.next(), target, it.service) }

    private fun headers(): Map<String, String> =
        if (transport.mode is ClientMode.User) {
            caller.scopeHeaderOf(target)?.let { mapOf(WowHeaders.SCOPE to it) }.orEmpty()
        } else {
            emptyMap()
        }

    private fun parseEntry(node: JsonNode): DatasetEntry {
        val obj = node as? ObjectNode
            ?: throw invalidPayload("Dataset entry on $peer expected a JSON object.")
        val name = requiredString(obj, "name")
        val context = requiredString(obj, "context")
        val dataset = requiredString(obj, "dataset")
        val path = requiredString(obj, "path")
        if (!isSameOriginPath(path)) {
            throw invalidPayload("Dataset entry on $peer field 'path' must be $SAME_ORIGIN_PATH_RULE.")
        }
        return DatasetEntry(
            name = name,
            context = context,
            dataset = dataset,
            title = optionalString(obj, "title"),
            path = path,
            description = optionalString(obj, "description"),
            version = optionalString(obj, "version"),
            tags = strings(obj, "tags", "Dataset entry '$name'"),
        )
    }

    /** The strings of the optional array [field] of [obj], which [what] names in a failure; none without it. */
    private fun strings(obj: ObjectNode, field: String, what: String): List<String> {
        val node = obj[field]
        return when {
            node == null || node.isNull -> emptyList()
            node is ArrayNode -> node.iterator().asSequence().map { element ->
                if (!element.isString) {
                    throw invalidPayload("$what: the field '$field' must contain only strings.")
                }
                element.stringValue()
            }.toList()
            else -> throw invalidPayload("$what: the field '$field' must be an array.")
        }
    }

    private fun requiredString(obj: ObjectNode, field: String): String =
        obj[field]?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() }
            ?: throw invalidPayload("Dataset entry on $peer is missing non-blank string field '$field'.")

    private fun optionalString(obj: ObjectNode, field: String): String? {
        val node = obj[field] ?: return null
        if (node.isNull) return null
        if (!node.isString) throw invalidPayload("Dataset entry on $peer field '$field' must be a string.")
        return node.stringValue()
    }

    private fun invalidPayload(detail: String, cause: Throwable? = null): RuntimeException = PeerProblem(
        status = PeerProblem.BAD_GATEWAY,
        code = FrameworkCodes.QUERY_FAILED,
        detail = detail,
        result = null,
        retry = RetryAdvice.NONE,
        retryAfter = null,
        cause = cause,
    ).exception(detail)

    private companion object {
        const val DATASETS_PATH = PublicRoutes.DATASETS
        const val DATASETS = "datasets"
        const val MISSING = "missing"
    }
}
