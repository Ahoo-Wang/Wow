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

package me.ahoo.wow.architecture

import me.ahoo.wow.architecture.SourceLexer.balanced
import me.ahoo.wow.architecture.SourceLexer.parseJsonObject
import me.ahoo.wow.architecture.SourceLexer.skipWhitespace
import me.ahoo.wow.architecture.SourceLexer.statementEnd
import java.io.File

/**
 * Guards the trade-offs principle (`documentation/designs/principles.md`, line 144):
 * 1. Every declared `wow.*` configuration key (in `spring-configuration-metadata.json`, `configuration-maps.json`, and
 *    `ProviderOption` declarations) is bound and read by deployable main code (not test-only), or explicitly marked
 *    deprecated. A key is read when the property it binds is, and so is each property on the way to it from its root:
 *    [PropertyReads] follows every read to the class that declares the property, so that a key is never excused by
 *    another one, or by an unrelated type, of the same name. Listing a provider's option among its options reads it not.
 *    A read counts wherever it stands in main code: whether anything calls the function around it is not followed.
 * 2. Every persisted storage field/column declared in store constants or DDL across `backends` (`mongo`, `postgres`,
 *    `clickhouse`, `elasticsearch`) and `core/spi` is used by deployable main code, or explicitly documented as an
 *    evolution-reserved format field (format version, `requires`, read-before-write) or tracked for removal
 *    ([StorageFieldReachability]).
 */
object KeyAndStorageReachabilityRules {
    /** Published main modules and platform servers scanned as deployable main code. */
    val PROJECTS: List<WowProject> =
        (ArchitectureRules.MODULES - ArchitectureRules.TEST_MODULES.toSet()) + ArchitectureRules.PLATFORM_SERVERS

    /**
     * Persisted storage fields retained intentionally for format evolution (format version, `requires`,
     * read-before-write), each keyed by `<relativePath>:<fieldOrColumn>` with a non-blank evolution explanation.
     */
    val EVOLUTION_RESERVED_FIELDS: Map<String, String> = emptyMap()

    /**
     * Unused constants tracked by open 10.0.0 issues (`violates-principles`) so they cannot regress and are deleted
     * here once removed.
     */
    val TRACKED_STORAGE_DEFECTS: Map<String, String> = mapOf(
        "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/query/MongoSnapshotDocuments.kt:DELETED" to
            "tracked by #11564: unused; the file reads SnapshotFields.DELETED, and the store MongoSnapshotStore.DELETED",
        "core/spi/src/main/kotlin/me/ahoo/wow/spi/snapshot/SnapshotRebuilds.kt:COMPONENT" to
            "tracked by #11564: unused SPI constant with zero references",
    )

    /** Completeness statistics returned by [auditWowKeys] and [auditStorageFields] for floor assertions. */
    data class KeyAuditResult(
        val metadataKeysScanned: Int,
        val providerOptionsScanned: Int,
        val violations: List<String>,
    )

    data class StorageAuditResult(
        val postgresTablesScanned: Int,
        val postgresColumnsScanned: Int,
        val clickHouseColumnsScanned: Int,
        val mongoConstantsScanned: Int,
        val elasticsearchConstantsScanned: Int,
        val spiConstantsScanned: Int,
        val violations: List<String>,
    )

    private const val METADATA_SUFFIX = "src/main/resources/META-INF/spring-configuration-metadata.json"
    private const val MAPS_METADATA_PATH = "host/spring-boot/src/test/resources/configuration-maps.json"
    private val SKIPPED_DIRS = setOf("build", "node_modules", ".git", ".gradle", ".kotlin", ".claude", ".idea")

    private val PROVIDER_OPTION_DECL = Regex(
        """(?:(?:private|internal|public)\s+)?(?:val\s+(\w+)\s*(?::[^=]+)?=\s*)?""" +
            """ProviderOption\.(\w+)\s*\(\s*(?:name\s*=\s*)?(?:"([^"]+)"|([A-Z][A-Z0-9_]*))""",
    )
    private val CONST_STRING_DECL = Regex("""\bconst\s+val\s+([A-Z][A-Z0-9_]*)\s*(?::\s*String)?\s*=\s*"([^"]*)"""")
    private val CONDITIONAL_ON_PROPERTY = Regex("""@ConditionalOnProperty\s*\(([^)]+)\)""", RegexOption.DOT_MATCHES_ALL)
    private val TEMPLATE_EXPR = Regex("""\$\{([\w.]+)}|\$([A-Za-z_][A-Za-z0-9_]*)""")

    private const val GETTER = """(?:get\s*\(\s*\)\s*)?"""
    private const val LIST_BUILDER =
        """(?:listOf|listOfNotNull|buildList|mutableListOf|setOf|setOfNotNull|buildSet|mutableSetOf)\b\s*"""

    /** `val options: List<ProviderOption<*>>` up to its value, a getter's or a delegate's included. */
    private val TYPED_OPTION_LIST = Regex(
        """\bval\s+\w+\s*:\s*(?:List|Set|Collection|Iterable)\s*<\s*ProviderOption\s*<[^>]*>\s*>\s*""" +
            GETTER + """(?:=|by\s+lazy\b|(?=\{))\s*""",
    )

    /** `val ALL = BASE + listOf`, and `+ setOf`, up to the builder's arguments. */
    private val OPTION_LIST_BUILDER =
        Regex("""(?:\bval\s+\w+\s*$GETTER=\s*(?:[\w.]+\s*\+\s*)*|\+\s*)$LIST_BUILDER""")

    /** An element of a list that is a name alone, not something read from it. */
    private val LISTED_NAME = Regex("""(?<=[(,])\s*(?:\w+\s*\.\s*)*\w+\s*(?=[,)])""")

    private val PROVIDER_KEY_PREFIXES = listOf(
        "wow.stores.<name>.",
        "wow.peer.dns.",
        "wow.mongo.",
        "wow.postgres.",
        "wow.elasticsearch.",
        "wow.kafka.",
        "wow.clickhouse.",
    )

    private data class MetadataProperty(
        val name: String,
        val sourceType: String,
        val deprecated: Boolean,
    )

    /** Checks every declared `wow.*` configuration key and `ProviderOption` across deployable main code. */
    fun wowKeyViolations(repositoryRoot: File, projects: List<WowProject> = PROJECTS): List<String> =
        auditWowKeys(repositoryRoot, projects).violations

    /** Runs the full `wow.*` key and `ProviderOption` audit, returning both counts and violations. */
    fun auditWowKeys(repositoryRoot: File, projects: List<WowProject> = PROJECTS): KeyAuditResult {
        val sources = MainSource.load(repositoryRoot, projects)
        val serviceRegistrations = loadServiceRegistrations(repositoryRoot, projects)
        val metadataProps = loadMetadataProperties(repositoryRoot)
        val violations = ArrayList<String>()

        violations += checkMetadataKeys(metadataProps, sources, serviceRegistrations)
        val (optCount, optViolations) = checkProviderOptions(sources)
        violations += optViolations
        return KeyAuditResult(metadataProps.size, optCount, violations.sorted())
    }

    /** Checks every persisted storage field/column across backends and `core/spi`. */
    fun storageFieldViolations(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        evolutionReserved: Map<String, String> = EVOLUTION_RESERVED_FIELDS,
        trackedDefects: Map<String, String> = TRACKED_STORAGE_DEFECTS,
    ): List<String> = auditStorageFields(repositoryRoot, projects, evolutionReserved, trackedDefects).violations

    /** Runs the full storage field/column audit, returning per-backend scan counts and violations. */
    fun auditStorageFields(
        repositoryRoot: File,
        projects: List<WowProject> = PROJECTS,
        evolutionReserved: Map<String, String> = EVOLUTION_RESERVED_FIELDS,
        trackedDefects: Map<String, String> = TRACKED_STORAGE_DEFECTS,
    ): StorageAuditResult = StorageFieldReachability.audit(
        sources = MainSource.load(repositoryRoot, projects),
        evolutionReserved = evolutionReserved,
        trackedDefects = trackedDefects,
    )

    private fun checkMetadataKeys(
        props: List<MetadataProperty>,
        sources: List<MainSource>,
        serviceRegistrations: String,
    ): List<String> {
        val violations = ArrayList<String>()
        val conditionalKeys = collectConditionalKeys(sources)
        val reads = PropertyReads(sources)
        val checkedClasses = HashSet<String>()

        for (prop in props) {
            if (prop.deprecated) continue
            val outerFqn = prop.sourceType.substringBefore('$')
            val decl = reads.typeOf(outerFqn)?.source
            if (decl == null) {
                violations += "${prop.name}: declaring sourceType ${prop.sourceType} not found in main sources"
                continue
            }
            if (checkedClasses.add(outerFqn)) {
                checkSourceTypeBound(prop.name, outerFqn, decl, sources, serviceRegistrations)?.let(violations::add)
            }
            if (isProviderType(outerFqn)) {
                checkProviderMetadataKey(prop, decl, sources)?.let(violations::add)
            } else {
                checkPropertiesKey(prop, decl, reads, conditionalKeys)?.let(violations::add)
            }
        }
        return violations
    }

    private fun checkSourceTypeBound(
        keyName: String,
        outerFqn: String,
        decl: MainSource,
        sources: List<MainSource>,
        serviceRegistrations: String,
    ): String? {
        val outerSimple = outerFqn.substringAfterLast('.')
        val boundInOther = sources.any { it.path != decl.path && outerSimple in it.identifiers }
        val boundInSameFile = (decl.identifiers[outerSimple] ?: 0) > 1
        val boundInServices = outerFqn in serviceRegistrations
        return if (!boundInOther && !boundInSameFile && !boundInServices) {
            "$keyName: sourceType $outerFqn is never referenced or registered in main code"
        } else {
            null
        }
    }

    private fun checkProviderMetadataKey(
        prop: MetadataProperty,
        decl: MainSource,
        sources: List<MainSource>,
    ): String? {
        val optionName = stripProviderPrefix(prop.name)
        val allowedRoots = setOf(decl.moduleRoot, "core/spi")
        val declaredInModule = sources.any { src ->
            src.moduleRoot in allowedRoots &&
                PROVIDER_OPTION_DECL.findAll(src.noComments).any { it.groupValues[3] == optionName }
        }
        return if (!declaredInModule) {
            "${prop.name}: provider option \"$optionName\" is not declared by ProviderOption in ${decl.moduleRoot} or core/spi"
        } else {
            null
        }
    }

    private fun checkPropertiesKey(
        prop: MetadataProperty,
        decl: MainSource,
        reads: PropertyReads,
        conditionalKeys: Set<String>,
    ): String? {
        val path = prop.name.split('.').filterNot { it.startsWith('<') || it.startsWith('[') || it.endsWith(']') }
            .map(::kebabToCamel)
        val type = reads.typeOf(prop.sourceType)
        val declarer = type?.let { reads.declarerOf(it, path.last()) }
            ?: return "${prop.name}: property '${path.last()}' not declared in ${decl.path}"
        if (prop.name in conditionalKeys) return null
        if (!reads.isRead(declarer, path.last())) {
            return "${prop.name}: property '${prop.sourceType}.${path.last()}' is never read by deployable main code"
        }
        return if (isWayRead(reads, path.dropLast(1), type)) {
            null
        } else {
            "${prop.name}: no property that leads to ${prop.sourceType} is read by deployable main code"
        }
    }

    /**
     * Whether the properties named [way], from the root to the one that holds [held], are read as well: a value read
     * from `ParkedSpecProperties` does not show that the one under `wow.schedules.<name>.parked` is.
     */
    private fun isWayRead(reads: PropertyReads, way: List<String>, held: PropertyReads.TypeRef): Boolean {
        val name = way.lastOrNull() ?: return true
        val rest = way.dropLast(1)
        val holders = reads.holdersOf(name, held)
        // Held by nothing, it is a root of its own, bound at its prefix.
        if (holders.isEmpty()) return true
        // Of the classes that hold it under this name, those the rest of the way leads to.
        val onWay = holders.filter { rest.isNotEmpty() && reads.holdersOf(rest.last(), it).isNotEmpty() }.ifEmpty { holders }
        return onWay.any { reads.isRead(it, name) && isWayRead(reads, rest, it) }
    }

    private fun checkProviderOptions(sources: List<MainSource>): Pair<Int, List<String>> {
        val violations = ArrayList<String>()
        val uses = MemberUses { MainSource.blank(it.templated, optionListRanges(it.code)) }
        var count = 0
        for (src in sources) {
            for (match in PROVIDER_OPTION_DECL.findAll(src.noComments)) {
                count++
                val valName = match.groupValues[1]
                val literalName = match.groupValues[3]
                val constName = match.groupValues[4]
                if (valName.isNotEmpty()) {
                    if (!uses.isUsed(src, match.range.first, valName, sources)) {
                        val label = literalName.ifEmpty { constName }
                        violations += "${src.path}: ProviderOption $valName (\"$label\") is declared but never read in main code"
                    }
                } else if (literalName.isNotEmpty()) {
                    val occurrences = sources.sumOf { countOccurrences(it.noComments, "\"$literalName\"") }
                    if (occurrences <= 1) {
                        violations += "${src.path}: inline ProviderOption(\"$literalName\") is never read in main code"
                    }
                }
            }
        }
        return count to violations
    }

    /**
     * Where [code] lists options, which reads none of them: the whole value of a `List<ProviderOption<*>>`, its getter's
     * or delegate's included, and each name that stands alone in any other list a `val` or a `+` takes.
     */
    private fun optionListRanges(code: String): List<IntRange> {
        val typed = TYPED_OPTION_LIST.findAll(code).map { match ->
            val value = match.range.last + 1
            val end = if (code.startsWith("{", value)) balanced(code, value, '{', '}') else statementEnd(code, value)
            value until end
        }
        val named = OPTION_LIST_BUILDER.findAll(code).flatMap { match ->
            val open = skipWhitespace(code, match.range.last + 1)
            val end = when {
                code.startsWith("(", open) -> balanced(code, open, '(', ')')
                code.startsWith("{", open) -> balanced(code, open, '{', '}')
                else -> open
            }
            LISTED_NAME.findAll(code.substring(open, minOf(end + 1, code.length))).map {
                open + it.range.first..open + it.range.last
            }
        }
        return (typed + named).toList()
    }

    private fun collectConditionalKeys(sources: List<MainSource>): Set<String> {
        val constants = resolveStringConstants(sources)
        val keys = HashSet<String>()
        for (src in sources) {
            val owners = ownerNames(src)
            for (match in CONDITIONAL_ON_PROPERTY.findAll(src.noComments)) {
                val args = match.groupValues[1]
                val prefix = extractNamedArg(args, "prefix", constants, owners)
                val names = extractListOrSingleArg(args, "name", constants, owners) +
                    extractListOrSingleArg(args, "value", constants, owners) +
                    extractPositionalFirstArg(args, constants, owners)
                for (name in names) {
                    val full = if (prefix.isNullOrEmpty()) name else "$prefix.$name"
                    if (full.startsWith("wow.")) keys += full
                }
            }
        }
        return keys
    }

    private fun ownerNames(source: MainSource): List<String> = source.types.mapNotNull { it.simpleName }

    private fun resolveStringConstants(sources: List<MainSource>): Map<String, String> {
        val raw = HashMap<String, String>()
        for (src in sources) {
            for (match in CONST_STRING_DECL.findAll(src.noComments)) {
                val name = match.groupValues[1]
                val value = match.groupValues[2]
                raw.putIfAbsent(name, value)
                for (type in ownerNames(src)) raw["$type.$name"] = value
            }
        }
        val resolved = HashMap(raw)
        repeat(4) {
            for ((key, value) in resolved.entries.toList()) {
                if ('$' !in value) continue
                val ownerPrefix = key.substringBefore('.', "").takeIf { '.' in key }
                resolved[key] = interpolate(value, resolved, ownerPrefix)
            }
        }
        return resolved
    }

    private fun interpolate(value: String, constants: Map<String, String>, ownerPrefix: String?): String =
        TEMPLATE_EXPR.replace(value) { match ->
            val ref = match.groupValues[1].ifEmpty { match.groupValues[2] }
            ownerPrefix?.let { constants["$it.$ref"] } ?: constants[ref] ?: match.value
        }

    private fun extractNamedArg(
        args: String,
        param: String,
        constants: Map<String, String>,
        fileTypes: List<String>,
    ): String? {
        val match = Regex("""\b$param\s*=\s*(?:"([^"]+)"|([\w.]+))""").find(args) ?: return null
        val literal = match.groupValues[1]
        return if (literal.isNotEmpty()) {
            interpolate(literal, constants, fileTypes.firstOrNull())
        } else {
            resolveConstantRef(match.groupValues[2], constants, fileTypes)
        }
    }

    private fun extractListOrSingleArg(
        args: String,
        param: String,
        constants: Map<String, String>,
        fileTypes: List<String>,
    ): List<String> {
        val arrayMatch = Regex("""\b$param\s*=\s*\[([^\]]*)]""").find(args)
        if (arrayMatch != null) {
            val inner = arrayMatch.groupValues[1]
            val literals = Regex(""""([^"]+)"""").findAll(inner)
                .map { interpolate(it.groupValues[1], constants, fileTypes.firstOrNull()) }
                .toList()
            val refs = Regex("""\b([\w.]*[A-Z][A-Z0-9_]*)\b""").findAll(inner)
                .mapNotNull { resolveConstantRef(it.groupValues[1], constants, fileTypes) }
                .toList()
            return literals + refs
        }
        return listOfNotNull(extractNamedArg(args, param, constants, fileTypes))
    }

    private fun extractPositionalFirstArg(
        args: String,
        constants: Map<String, String>,
        fileTypes: List<String>,
    ): List<String> {
        val first = args.substringBefore(',').trim()
        if (first.isEmpty() || '=' in first) return emptyList()
        val literal = Regex("""^"([^"]+)"$""").find(first)?.groupValues?.get(1)
        if (literal != null) return listOf(interpolate(literal, constants, fileTypes.firstOrNull()))
        return listOfNotNull(resolveConstantRef(first, constants, fileTypes))
    }

    private fun resolveConstantRef(ref: String, constants: Map<String, String>, fileTypes: List<String>): String? =
        fileTypes.firstNotNullOfOrNull { type -> constants["$type.$ref"] } ?: constants[ref]

    private fun loadServiceRegistrations(repositoryRoot: File, projects: List<WowProject>): String =
        projects.map { File(repositoryRoot, "${it.dir}/src/main/resources/META-INF/services") }
            .filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile }.toList() }
            .joinToString("\n") { it.readText() }

    private fun loadMetadataProperties(repositoryRoot: File): List<MetadataProperty> =
        metadataFiles(repositoryRoot).flatMap(::parseMetadataFile)

    private fun metadataFiles(repositoryRoot: File): List<File> {
        val files = repositoryRoot.walkTopDown()
            .onEnter { dir -> dir == repositoryRoot || (dir.name !in SKIPPED_DIRS && !dir.name.startsWith(".")) }
            .filter { it.isFile && it.invariantSeparatorsPath.endsWith(METADATA_SUFFIX) }
            .sortedBy { it.invariantSeparatorsPath }
            .toMutableList()
        val mapsFile = File(repositoryRoot, MAPS_METADATA_PATH)
        if (mapsFile.isFile) files += mapsFile
        return files
    }

    private fun parseMetadataFile(file: File): List<MetadataProperty> {
        val root = parseJsonObject(file.readText())
        val props = root["properties"] as? List<*> ?: return emptyList()
        return props.mapNotNull { entry ->
            val obj = entry as? Map<*, *> ?: return@mapNotNull null
            val name = (obj["name"] as? String)?.takeIf { it.startsWith("wow.") } ?: return@mapNotNull null
            MetadataProperty(
                name = name,
                sourceType = obj["sourceType"] as? String ?: "",
                deprecated = obj["deprecation"] != null,
            )
        }
    }

    private fun isProviderType(outerFqn: String): Boolean =
        outerFqn.endsWith("Provider") || outerFqn.endsWith("PeerDiscovery")

    private fun stripProviderPrefix(key: String): String {
        for (prefix in PROVIDER_KEY_PREFIXES) {
            if (key.startsWith(prefix)) return key.removePrefix(prefix)
        }
        return key.substringAfter('.').substringAfter('.')
    }

    private fun kebabToCamel(segment: String): String {
        val parts = segment.split('-')
        return buildString {
            append(parts.first())
            for (i in 1 until parts.size) {
                val part = parts[i]
                if (part.isNotEmpty()) {
                    append(part[0].uppercaseChar())
                    append(part.substring(1))
                }
            }
        }
    }

    private fun countOccurrences(text: String, needle: String): Int {
        var count = 0
        var from = 0
        while (true) {
            val idx = text.indexOf(needle, from)
            if (idx < 0) return count
            count++
            from = idx + needle.length
        }
    }
}
