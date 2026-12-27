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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.ManifestJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.math.BigDecimal
import java.net.URI
import java.net.URL

/**
 * The effective [schemas] of a module, by key, and who declares each: the module itself, in its own
 * `wow { schemaOverrides }` ([explicitKeys]), or api modules alone, by the names, sorted, of the
 * [SchemaOverrideResources.RESOURCE] entries that hold it ([classpathSources]). A key the module declares is its own,
 * whatever the classpath declares of it too.
 */
internal class ResolvedOverrides(
    val schemas: Map<String, ObjectNode>,
    val explicitKeys: Set<String>,
    val classpathSources: Map<String, List<String>>,
)

/**
 * Declarative schema overrides packaged on the classpath at [RESOURCE] by api modules (`me.ahoo.wow.api`), and the
 * shared validation for both classpath and explicit `wow { schemaOverrides }` declarations.
 *
 * - Producer ([write]): validates every entry (non-blank key, valid JSON Schema object, no non-object schema where
 *   Wow's reader takes a schema object, no integer without a width format or safe bounds) and writes them
 *   deterministically (sorted keys, UTF-8) to [RESOURCE], a JSON object of format [FORMAT] holding them by key:
 *   `{"format":1,"overrides":{"<key>":{…}}}`.
 * - Consumer ([resolve]): scans every [RESOURCE] on the classpath in deterministic order, refusing one of another
 *   format or of none, merges them with the
 *   consumer's explicit `wow { schemaOverrides }`, allows identical duplicates across jars, lets explicit consumer
 *   overrides win, and fails cleanly when two classpath sources declare conflicting schemas for a key the consumer did
 *   not explicitly override. [resolveWithSources] also tells who declares each, for what is said of a key that applies
 *   to nothing ([UnappliedOverrides]).
 */
internal object SchemaOverrideResources {
    /** Classpath resource packaged inside api jars holding declarative schema overrides. */
    const val RESOURCE: String = "META-INF/wow/schema-overrides.json"

    /** The format of [RESOURCE] this version writes and reads. */
    const val FORMAT: Int = 1

    private const val OVERRIDES: String = "overrides"
    private const val MINIMUM: String = "minimum"
    private const val MAXIMUM: String = "maximum"
    private const val EXCLUSIVE_MINIMUM: String = "exclusiveMinimum"
    private const val EXCLUSIVE_MAXIMUM: String = "exclusiveMaximum"

    /** The largest integer an IEEE-754 double holds without rounding (`2^53 - 1`). */
    private const val MAX_SAFE_INTEGER: Long = 9_007_199_254_740_991L
    private val SAFE_MIN: BigDecimal = BigDecimal.valueOf(-MAX_SAFE_INTEGER)
    private val SAFE_MAX: BigDecimal = BigDecimal.valueOf(MAX_SAFE_INTEGER)
    private val BELOW_SAFE_MIN: BigDecimal = BigDecimal.valueOf(-MAX_SAFE_INTEGER - 1L)
    private val ABOVE_SAFE_MAX: BigDecimal = BigDecimal.valueOf(MAX_SAFE_INTEGER + 1L)

    private val defaultMapper: JsonMapper = JsonMapper.builder().build()

    /**
     * Validates each entry of [overrides] and writes them deterministically (sorted keys, UTF-8) to [RESOURCE] under
     * [outputDirectory], clearing [outputDirectory] first. Writes no file when [overrides] is empty.
     */
    fun write(overrides: Map<String, String>, outputDirectory: File, mapper: JsonMapper = defaultMapper) {
        outputDirectory.deleteRecursively()
        outputDirectory.mkdirs()
        if (overrides.isEmpty()) return
        val sorted = linkedMapOf<String, ObjectNode>()
        overrides.entries.sortedBy { it.key }.forEach { (key, schema) ->
            sorted[key] = parse(key, schema, mapper)
        }
        val target = File(outputDirectory, RESOURCE)
        target.parentFile.mkdirs()
        val text = ManifestJson.pretty(linkedMapOf("format" to FORMAT, OVERRIDES to sorted)) + "\n"
        target.writeText(text, Charsets.UTF_8)
    }

    /**
     * Resolves the effective schema overrides from all [RESOURCE] entries visible to [classLoader] merged with the
     * consumer's [explicit] overrides. Explicit entries take precedence over classpath entries; identical entries
     * across classpath sources are accepted; conflicting classpath entries for a key not in [explicit] fail naming
     * every conflicting source and the key.
     */
    fun resolve(
        classLoader: ClassLoader,
        explicit: Map<String, String>,
        mapper: JsonMapper = defaultMapper,
    ): Map<String, ObjectNode> = resolveWithSources(classLoader, explicit, mapper).schemas

    /** The same overrides as [resolve], with who declares each. */
    fun resolveWithSources(
        classLoader: ClassLoader,
        explicit: Map<String, String>,
        mapper: JsonMapper = defaultMapper,
    ): ResolvedOverrides {
        val parsedExplicit = explicit.entries.sortedBy { it.key }.associate { (key, schema) ->
            key to parse(key, schema, mapper)
        }
        val fromClasspath = linkedMapOf<String, MutableList<Pair<String, ObjectNode>>>()
        val urls = classLoader.getResources(RESOURCE).asSequence()
            .distinctBy { it.toExternalForm() }
            .sortedBy { it.toExternalForm() }
            .toList()
        for (url in urls) {
            val source = sourceName(url)
            read(url, source, mapper).forEach { (key, schema) ->
                fromClasspath.computeIfAbsent(key) { mutableListOf() }.add(source to schema)
            }
        }
        val conflicts = fromClasspath.entries
            .filter { (key, declarations) ->
                key !in parsedExplicit && declarations.map { it.second }.distinct().size > 1
            }
            .sortedBy { it.key }
        check(conflicts.isEmpty()) {
            "Conflicting schema overrides in $RESOURCE on the classpath:\n" +
                conflicts.joinToString("\n") { (key, declarations) ->
                    val sources = declarations.map { it.first }.distinct().sorted().joinToString(" and ")
                    "- $key is declared differently by $sources"
                } +
                "\nAlign the producing api modules or declare an explicit override in " +
                "wow { schemaOverrides.put(\"<key>\", \"<JSON Schema>\") }."
        }
        val merged = linkedMapOf<String, ObjectNode>()
        fromClasspath.entries.sortedBy { it.key }.forEach { (key, declarations) ->
            merged[key] = declarations.first().second
        }
        merged.putAll(parsedExplicit)
        val classpathSources = fromClasspath.filterKeys { it !in parsedExplicit }
            .mapValues { (_, declarations) -> declarations.map { it.first }.distinct().sorted() }
        return ResolvedOverrides(merged, parsedExplicit.keys, classpathSources)
    }

    /** Parses and validates one explicit schema override entry ([type] -> [schema]). */
    fun parse(type: String, schema: String, mapper: JsonMapper = defaultMapper): ObjectNode {
        require(type.isNotBlank()) { "A schema override key must not be blank." }
        val node = try {
            mapper.readTree(schema)
        } catch (failure: JacksonException) {
            throw IllegalArgumentException(
                "The schema override of $type is not valid JSON: ${failure.originalMessage}",
                failure,
            )
        }
        return validateSchemaObject(type, node, exactTree(schema, mapper), schema)
    }

    /** Reads and validates one classpath [RESOURCE] file from [url], naming [source] in any error. */
    private fun read(url: URL, source: String, mapper: JsonMapper): Map<String, ObjectNode> {
        val text = url.openStream().use { it.reader(Charsets.UTF_8).readText() }
        val root = try {
            mapper.readTree(text)
        } catch (failure: JacksonException) {
            throw IllegalArgumentException(
                "The classpath schema overrides resource $source is not valid JSON: ${failure.originalMessage}",
                failure,
            )
        }
        require(root is ObjectNode) {
            "The classpath schema overrides resource $source is not a JSON object."
        }
        val format = root.get("format")
        require(format != null && format.isInt && format.intValue() == FORMAT) {
            "The classpath schema overrides resource $source is of format ${format ?: "none"}; this version reads " +
                "format $FORMAT."
        }
        val overrides = root.get(OVERRIDES)
        require(overrides is ObjectNode) {
            "The classpath schema overrides resource $source holds no \"$OVERRIDES\" object."
        }
        val exactOverrides = (exactTree(text, mapper) as ObjectNode).get(OVERRIDES) as ObjectNode
        val parsed = linkedMapOf<String, ObjectNode>()
        overrides.properties().sortedBy { it.key }.forEach { (key, value) ->
            require(key.isNotBlank()) {
                "A schema override key in $source must not be blank."
            }
            parsed[key] = validateSchemaObject(key, value, exactOverrides.get(key), value.toString(), source)
        }
        return parsed
    }

    private fun exactTree(text: String, mapper: JsonMapper): JsonNode =
        mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(text)

    private fun validateSchemaObject(
        type: String,
        node: JsonNode,
        exact: JsonNode,
        rawDescription: String,
        source: String? = null,
    ): ObjectNode {
        val location = source?.let { " in $it" }.orEmpty()
        require(node is ObjectNode) {
            "The schema override of $type$location is not a JSON object: $rawDescription"
        }
        val dialectProblems = SchemaDialect.problems(plainValue(exact))
        require(dialectProblems.isEmpty()) {
            if (dialectProblems.size == 1) {
                "The schema override of $type$location: ${dialectProblems.single()}."
            } else {
                "The schema override of $type$location is outside Wow's schema dialect:\n" +
                    dialectProblems.joinToString("\n") { "- $it" }
            }
        }
        val unbounded = unboundedIntegerIn(exact as ObjectNode, "")
        if (unbounded != null) {
            val at = if (unbounded.isEmpty()) "" else " at $unbounded"
            throw IllegalArgumentException(
                "The schema override of $type$location declares an integer$at without a format or safe bounds: " +
                    "set \"format\" to \"int32\", \"int64\" or \"bigint\", or bound its values within " +
                    "[-$MAX_SAFE_INTEGER, $MAX_SAFE_INTEGER] with \"enum\", \"const\", or \"minimum\" and \"maximum\".",
            )
        }
        return node
    }

    /** Converts [node] (parsed with [DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS]) to plain JDK values. */
    private fun plainValue(node: JsonNode): Any? = when {
        node.isNull || node.isMissingNode -> null
        node.isBoolean -> node.booleanValue()
        node.isNumber -> node.decimalValue()
        node.isString -> node.asString()
        node is ArrayNode -> List(node.size()) { plainValue(node.get(it)) }
        node is ObjectNode -> linkedMapOf<String, Any?>().apply {
            node.properties().forEach { (k, v) -> put(k, plainValue(v)) }
        }
        else -> node.toString()
    }

    /**
     * The first place of [schema] declaring an `integer` with neither a width format ([WireTypes.INTEGER_FORMATS]) nor
     * bounds keeping every value within `±(2^53 - 1)` ([MAX_SAFE_INTEGER]), or null when none does. Walks the schema
     * positions already validated by [SchemaDialect], using [BigDecimal]-backed numbers so fractional bounds past
     * `2^52` are never rounded into false acceptance.
     */
    private fun unboundedIntegerIn(schema: ObjectNode, place: String): String? {
        if (needsIntegerFormat(schema)) return place
        val prefix = if (place.isEmpty()) "" else "$place."
        val properties = (schema.get(SchemaShapes.PROPERTIES) as? ObjectNode)?.properties().orEmpty()
            .map { (name, child) -> "${prefix}properties.$name" to (child as ObjectNode) }
        val members = SchemaShapes.BRANCHES.flatMap { keyword ->
            (schema.get(keyword) as? ArrayNode)?.mapIndexed { index, child ->
                "$prefix$keyword[$index]" to (child as ObjectNode)
            }.orEmpty()
        }
        val contained = SchemaShapes.CONTAINED.keys.mapNotNull { keyword ->
            (schema.get(keyword) as? ObjectNode)?.let { "$prefix$keyword" to it }
        }
        return (properties + members + contained).firstNotNullOfOrNull { (at, child) ->
            unboundedIntegerIn(child, at)
        }
    }

    private fun needsIntegerFormat(schema: ObjectNode): Boolean =
        includesIntegerType(schema) && !hasIntegerFormat(schema) && !isBoundedSafeInteger(schema)

    private fun includesIntegerType(schema: ObjectNode): Boolean = when (val type = schema.get(SchemaShapes.TYPE)) {
        is ArrayNode -> type.any { it.isString && it.asString() == SchemaShapes.INTEGER }
        else -> type != null && type.isString && type.asString() == SchemaShapes.INTEGER
    }

    private fun hasIntegerFormat(schema: ObjectNode): Boolean {
        val format = schema.get(SchemaShapes.FORMAT)
        return format != null && format.isString && format.asString() in WireTypes.INTEGER_FORMATS
    }

    private fun isBoundedSafeInteger(schema: ObjectNode): Boolean =
        isSafeConst(schema.get(SchemaShapes.CONST)) ||
            isSafeEnum(schema.get(SchemaShapes.ENUM)) ||
            isSafeRange(schema)

    private fun isSafeConst(node: JsonNode?): Boolean = node != null && isSafeIntegral(node)

    private fun isSafeEnum(node: JsonNode?): Boolean {
        if (node !is ArrayNode || node.isEmpty) return false
        val nonNull = node.filter { !it.isNull }
        return nonNull.isNotEmpty() && nonNull.all(::isSafeIntegral)
    }

    private fun isSafeRange(schema: ObjectNode): Boolean {
        val min = numberOf(schema.get(MINIMUM))
        val exMin = numberOf(schema.get(EXCLUSIVE_MINIMUM))
        val max = numberOf(schema.get(MAXIMUM))
        val exMax = numberOf(schema.get(EXCLUSIVE_MAXIMUM))
        val lowerSafe = (min != null && min > BELOW_SAFE_MIN) || (exMin != null && exMin >= BELOW_SAFE_MIN)
        val upperSafe = (max != null && max < ABOVE_SAFE_MAX) || (exMax != null && exMax <= ABOVE_SAFE_MAX)
        return lowerSafe && upperSafe
    }

    private fun numberOf(node: JsonNode?): BigDecimal? = node?.takeIf { it.isNumber }?.decimalValue()

    private fun isSafeIntegral(node: JsonNode): Boolean {
        val value = numberOf(node) ?: return false
        return value >= SAFE_MIN && value <= SAFE_MAX && value.stripTrailingZeros().scale() <= 0
    }

    /** Human-readable source path for a classpath resource [url] (jar entry or file path). */
    internal fun sourceName(url: URL): String = when (url.protocol) {
        "jar" -> {
            val raw = url.toExternalForm().removePrefix("jar:")
            val separator = raw.indexOf("!/")
            if (separator > 0 && raw.startsWith("file:")) {
                val jar = runCatching { File(URI(raw.substring(0, separator))).path }
                    .getOrElse { raw.substring(0, separator).removePrefix("file:") }
                jar + raw.substring(separator)
            } else {
                raw
            }
        }
        "file" -> runCatching { File(url.toURI()).path }.getOrElse { url.toExternalForm().removePrefix("file:") }
        else -> url.toExternalForm()
    }
}
