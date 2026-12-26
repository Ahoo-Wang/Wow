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

import me.ahoo.wow.architecture.ArchitectureRules.MODULES
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import kotlin.metadata.ClassKind
import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmDeclarationContainer
import kotlin.metadata.KmFunction
import kotlin.metadata.KmProperty
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.KmValueParameter
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.Metadata
import kotlin.metadata.jvm.fieldSignature
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.jvm.setterSignature
import kotlin.metadata.jvm.signature
import kotlin.metadata.jvm.syntheticMethodForAnnotations
import kotlin.metadata.kind

/**
 * The closure of the public API in Kotlin's own terms: the ABI dumps list the public members by their JVM signatures,
 * which erase a suspend function's return type (an `Object` beside a `Continuation`) and every generic argument
 * (`List`, `Flow`, `Map`), so a member can name a type no dump declares where [SurfaceRules.abiClosureViolations]
 * cannot see it (#7030). This rule reads the Kotlin metadata of each class a dump lists, from the compiled class
 * without loading it, and checks every type a listed member names: its parameters, receiver, return type, the
 * bounds of its type parameters and every argument of those types, as the class's supertypes.
 */
/** The compiled class of a class name in a module, or `null` when the module does not compile it. */
typealias ClassBytes = (WowProject, String) -> ByteArray?

object KotlinSignatureRules {
    /**
     * The `me/ahoo/wow` types a public member names in its Kotlin signature while no dump declares them, each with the
     * change that removes it. A fix removes its entry: an entry no member still names that way is stale.
     */
    val KOTLIN_SIGNATURE_ALLOWED: Map<String, String> = emptyMap()

    /**
     * Stable (unmarked) public members whose Kotlin signature names a `@WowSpi` type, keyed by `class.member: type`,
     * each with why it stays allowed (either an unavoidable supertype or a temporary entry while a sibling lane marks
     * it). A fix removes its entry: an entry no member still triggers is stale and fails the rule.
     */
    val STABLE_SPI_ALLOWED: Map<String, String> = mapOf(
        // Permanent supertype exceptions: test kits name the class without opt-in; its SPI members are marked @WowSpi.
        "me/ahoo/wow/kernel/memory/InMemoryTopics.<class>: me/ahoo/wow/spi/transport/TopicProducer" to
            "test and dev-host helper implementing SPI topic ports; SPI members are marked @WowSpi",
        "me/ahoo/wow/kernel/memory/InMemoryTopics.<class>: me/ahoo/wow/spi/transport/PartitionedSource" to
            "test and dev-host helper implementing SPI topic ports; SPI members are marked @WowSpi",
        "me/ahoo/wow/kernel/memory/InMemoryTopics.<class>: me/ahoo/wow/spi/transport/TopicAdmin" to
            "test and dev-host helper implementing SPI topic ports; SPI members are marked @WowSpi",
        "me/ahoo/wow/test/query/MemoryQueries.<class>: me/ahoo/wow/spi/read/TenantQueryApi" to
            "test-query helper implementing TenantQueryApi so specs pass it to givenQueries without opt-in",
        // Temporary entries removed when #10498 Part A marks the 20 internal node option types @InternalWowApi.
        "me/ahoo/wow/runtime/schedule/JobOptions.parked: me/ahoo/wow/spi/ledger/ParkedRetrySpec" to
            "removed by #10498 Part A (@InternalWowApi option types)",
        "me/ahoo/wow/runtime/subscription/ParkedRetryOptions.specOf: me/ahoo/wow/spi/ledger/ParkedAggregate" to
            "removed by #10498 Part A (@InternalWowApi option types)",
        "me/ahoo/wow/runtime/subscription/ParkedRetryOptions.specOf: me/ahoo/wow/spi/ledger/ParkedRetrySpec" to
            "removed by #10498 Part A (@InternalWowApi option types)",
        "me/ahoo/wow/runtime/subscription/ParkedRetryOptions.spec: me/ahoo/wow/spi/ledger/ParkedRetrySpec" to
            "removed by #10498 Part A (@InternalWowApi option types)",
        "me/ahoo/wow/runtime/subscription/ParkedRetryOptions.specs: me/ahoo/wow/spi/subscription/SubscriptionId" to
            "removed by #10498 Part A (@InternalWowApi option types)",
        "me/ahoo/wow/runtime/subscription/ParkedRetryOptions.specs: me/ahoo/wow/spi/ledger/ParkedRetrySpec" to
            "removed by #10498 Part A (@InternalWowApi option types)",
        "me/ahoo/wow/runtime/subscription/SubscriptionOptions.retries: me/ahoo/wow/spi/subscription/SubscriptionId" to
            "removed by #10498 Part A (@InternalWowApi option types)",
        "me/ahoo/wow/runtime/subscription/SubscriptionOptions.stalledAfters: " +
            "me/ahoo/wow/spi/subscription/SubscriptionId" to
            "removed by #10498 Part A (@InternalWowApi option types)",
        // Temporary entries for backends/clickhouse/** until the ClickHouse lane marks these declarations @WowSpi.
        "me/ahoo/wow/clickhouse/ClickHouseClients.ENDPOINT: me/ahoo/wow/spi/config/ProviderOption" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/ClickHouseClients.USERNAME: me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/ClickHouseClients.PASSWORD: me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/ClickHouseClients.DATABASE: me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/ClickHouseClients.OPERATION_TIMEOUT: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/ClickHouseClients.KEEP_ALIVE_TIMEOUT: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/ClickHouseClients.CONNECTION_TTL: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/query/ClickHouseDatasetBindings.<class>: " +
            "me/ahoo/wow/query/backend/CachedQueryBindings" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/query/ClickHouseDatasetBindings.<class>: " +
            "me/ahoo/wow/query/dataset/QueryDatasetSources" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/query/ClickHouseDatasetBindings." +
            "<init>(Lcom/clickhouse/client/api/Client;Lme/ahoo/wow/clickhouse/query/ClickHouseDatasetOptions;" +
            "Lme/ahoo/wow/query/dataset/QueryDatasetSources;)V: me/ahoo/wow/query/dataset/QueryDatasetSources" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkOptions.ddl: me/ahoo/wow/spi/Ddl" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.<class>: me/ahoo/wow/spi/sink/SinkProvider" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.available: me/ahoo/wow/spi/sink/SinkConfig" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.open: me/ahoo/wow/spi/sink/SinkConfig" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.open: me/ahoo/wow/spi/sink/StreamSinks" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.options: me/ahoo/wow/spi/config/ProviderOption" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.aggregateOptions: " +
            "me/ahoo/wow/spi/config/ProviderOption" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider\$Companion.options: me/ahoo/wow/spi/sink/SinkConfig" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider\$Companion.processorOf: " +
            "me/ahoo/wow/spi/sink/SinkConfig" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.DDL: me/ahoo/wow/spi/config/ProviderOption" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.DDL: me/ahoo/wow/spi/Ddl" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.ENABLED: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.BATCH_SIZE: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.MAX_BATCH_BYTES: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.INSERT_INTERVAL: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.DEDUPLICATION_WINDOW: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.GENERATION: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.INCLUDE_CLIENT_FACTS: " +
            "me/ahoo/wow/spi/config/ProviderOption\$Defaulted" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
        "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider.AGGREGATES: me/ahoo/wow/spi/config/ProviderOption" to
            "temporary until ClickHouse lane marks @WowSpi (#10498)",
    )

    private const val WOW_SPI = "Lme/ahoo/wow/api/annotation/WowSpi;"
    private const val EXPERIMENTAL = "Lme/ahoo/wow/api/annotation/ExperimentalWowApi;"

    private val DECLARED_CLASS = Regex("""^(?:public|protected) [^{]*?\bclass ([\w/$]+)""")
    private val MEMBER = Regex("""^\s+(?:public|protected) .*?\b(fun|field) (\S+) (\S+)$""")
    private val SYNTHETIC = Regex("""^\s+(?:public|protected) (?:static )?synthetic """)
    private const val WOW = "me/ahoo/wow/"

    /** A class a dump lists and the signatures of its listed members (`name(descriptor)` or `name:descriptor`). */
    private class Listed(val dump: String, val module: WowProject, val name: String, val members: Set<String>)

    private fun listed(repositoryRoot: File): List<Listed> = MODULES.flatMap { module ->
        val path = "${module.dir}/api/${module.name}.api"
        val dump = File(repositoryRoot, path)
        if (!dump.isFile) return@flatMap emptyList()
        val classes = mutableListOf<Listed>()
        var owner: String? = null
        var members = mutableSetOf<String>()
        dump.readLines().forEach { line ->
            DECLARED_CLASS.find(line)?.let {
                owner = it.groupValues[1]
                members = mutableSetOf()
                return@forEach
            }
            if (line == "}") {
                owner?.let { classes += Listed(path, module, it, members) }
                owner = null
                return@forEach
            }
            if (owner == null || SYNTHETIC.containsMatchIn(line)) return@forEach
            MEMBER.find(line)?.let { match ->
                val (kind, name, descriptor) = match.destructured
                members += if (kind == "fun") "$name$descriptor" else "$name:$descriptor"
            }
        }
        classes
    }

    /** The compiled class of [name] in [module], from its Kotlin output; `null` for a class it does not compile. */
    fun compiledClass(repositoryRoot: File, module: WowProject, name: String): ByteArray? =
        File(repositoryRoot, "${module.dir}/build/classes/kotlin/main/$name.class").takeIf { it.isFile }?.readBytes()

    /**
     * The members of the classes the ABI dumps of [MODULES] list whose Kotlin signature names a `me/ahoo/wow` type no
     * dump declares, outside [allowed], as `dump: class.member: type`, and each allowed type no member names that way
     * any more (a stale entry). A listed class [classBytes] cannot find fails the rule, so that a missing build is no
     * silent pass; a class without Kotlin metadata (a Java class) has no erased Kotlin signature and is skipped.
     */
    fun closureViolations(
        repositoryRoot: File,
        allowed: Map<String, String> = KOTLIN_SIGNATURE_ALLOWED,
        classBytes: ClassBytes = { module, name -> compiledClass(repositoryRoot, module, name) },
    ): List<String> {
        val classes = listed(repositoryRoot)
        val listedByName = classes.associateBy { it.name }
        val declared = listedByName.keys
        val leaked = mutableSetOf<String>()
        val violations = classes.flatMap { listed ->
            val bytes = classBytes(listed.module, listed.name)
                ?: return@flatMap listOf("${listed.dump}: ${listed.name}: no compiled class; build the module first")
            val metadata = metadataOf(bytes) ?: return@flatMap emptyList()
            val outer = companionOuter(metadata, listed.name)?.let(listedByName::get)
            val named = namedTypes(metadata, listed, outer)
            named.flatMap { (ownerMember, types) ->
                types.filter { it.startsWith(WOW) && it !in declared }.map { ownerMember to it }
            }.distinct().onEach { (_, type) -> leaked += type }
                .filter { (_, type) -> type !in allowed }
                .map { (ownerMember, type) -> "${listed.dump}: $ownerMember: $type" }
        }
        return violations + (allowed.keys - leaked).map { "stale entry: $it" }
    }

    /**
     * The stable (unmarked) public classes and members of the ABI dumps of [MODULES] whose Kotlin signature names a
     * `@WowSpi` type (or a nested type of one), outside [allowed] ([STABLE_SPI_ALLOWED]), as
     * `dump: class.member: type`, and each allowed `class.member: type` no declaration still exposes (a stale entry).
     *
     * A class marked `@WowSpi` or `@ExperimentalWowApi` (or nested in one) is skipped, as is any member or property
     * whose property-level metadata or every ABI-listed accessor/field carries either mark. Companion `@JvmField`
     * properties emitted onto their enclosing outer class are checked against the outer class's listed fields and
     * reported as `Outer.NAME`. ABI-absent declarations (`inline fun <reified>`, `@JvmSynthetic`, `typealias`, and
     * context parameters) are outside this rule's scope. A listed class [classBytes] cannot find fails the rule so a
     * missing build is never a silent pass.
     */
    fun stableSpiExposures(
        repositoryRoot: File,
        allowed: Map<String, String> = STABLE_SPI_ALLOWED,
        classBytes: ClassBytes = { module, name -> compiledClass(repositoryRoot, module, name) },
        spiMark: String = WOW_SPI,
        experimentalMark: String = EXPERIMENTAL,
    ): List<String> {
        val nonStableMarks = setOf(spiMark, experimentalMark)
        val classes = listed(repositoryRoot)
        val missing = mutableListOf<String>()
        val loaded = linkedMapOf<Listed, LoadedClass>()
        classes.forEach { listed ->
            val bytes = classBytes(listed.module, listed.name)
            if (bytes == null) {
                missing += "${listed.dump}: ${listed.name}: no compiled class; build the module first"
            } else {
                val defaultImpls = classBytes(listed.module, "${listed.name}\$DefaultImpls")
                loaded[listed] = LoadedClass(bytes, annotationsOf(bytes), defaultImpls?.let(::annotationsOf))
            }
        }
        val loadedByName = loaded.entries.associate { (listed, info) -> listed.name to (listed to info) }
        val classMarks = loaded.entries.associate { (listed, info) -> listed.name to info.annotations.classMarks }
        val spiTypes = loaded.keys.map { it.name }.filter { hasMarkInHierarchy(it, classMarks, spiMark) }.toSet()
        val nonStableClasses = loaded.keys.map { it.name }
            .filter { hasAnyMarkInHierarchy(it, classMarks, nonStableMarks) }
            .toSet()
        val matchedAllowed = mutableSetOf<String>()
        val violations = loaded.entries.flatMap { (listed, info) ->
            if (listed.name in nonStableClasses) return@flatMap emptyList()
            val metadata = metadataOf(info.bytes) ?: return@flatMap emptyList()
            val outer = companionOuter(metadata, listed.name)?.let(loadedByName::get)
            val named = stableNamedTypes(metadata, listed, info, outer, nonStableMarks)
            named.flatMap { (ownerMember, types) ->
                types.filter { it in spiTypes }.map { ownerMember to it }
            }.distinct().mapNotNull { (ownerMember, type) ->
                val key = "$ownerMember: $type"
                if (key in allowed) {
                    matchedAllowed += key
                    null
                } else {
                    "${listed.dump}: $key"
                }
            }
        }
        return missing + violations + (allowed.keys - matchedAllowed).sorted().map { "stale entry: $it" }
    }

    private fun companionOuter(metadata: KotlinClassMetadata, name: String): String? =
        if (metadata is KotlinClassMetadata.Class && metadata.kmClass.kind == ClassKind.COMPANION_OBJECT) {
            name.substringBeforeLast('$', missingDelimiterValue = "").takeIf(String::isNotEmpty)
        } else {
            null
        }

    private fun hasMarkInHierarchy(name: String, marks: Map<String, Set<String>>, mark: String): Boolean =
        hierarchyOf(name).any { mark in marks[it].orEmpty() }

    private fun hasAnyMarkInHierarchy(name: String, marks: Map<String, Set<String>>, wanted: Set<String>): Boolean =
        hierarchyOf(name).any { marks[it].orEmpty().any(wanted::contains) }

    private fun hierarchyOf(name: String): Sequence<String> = generateSequence(name) { current ->
        current.substringBeforeLast('$', missingDelimiterValue = "").takeIf(String::isNotEmpty)
    }

    private class LoadedClass(
        val bytes: ByteArray,
        val annotations: ClassAnnotations,
        val defaultImpls: ClassAnnotations?,
    )

    private class ClassAnnotations(
        val classMarks: Set<String>,
        val methods: Map<String, Set<String>>,
        val fields: Map<String, Set<String>>,
    ) {
        fun methodHasNonStable(signature: String?, marks: Set<String>): Boolean =
            signature != null && methods[signature].orEmpty().any(marks::contains)

        fun fieldHasNonStable(signature: String?, marks: Set<String>): Boolean =
            signature != null && fields[signature].orEmpty().any(marks::contains)
    }

    private fun annotationsOf(bytes: ByteArray): ClassAnnotations {
        val classMarks = mutableSetOf<String>()
        val methods = mutableMapOf<String, MutableSet<String>>()
        val fields = mutableMapOf<String, MutableSet<String>>()
        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                    classMarks += descriptor
                    return null
                }

                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    val bag = methods.getOrPut("$name$descriptor") { mutableSetOf() }
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                            bag += descriptor
                            return null
                        }
                    }
                }

                override fun visitField(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    value: Any?,
                ): FieldVisitor {
                    val bag = fields.getOrPut("$name:$descriptor") { mutableSetOf() }
                    return object : FieldVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                            bag += descriptor
                            return null
                        }
                    }
                }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
        return ClassAnnotations(classMarks, methods, fields)
    }

    private fun stableNamedTypes(
        metadata: KotlinClassMetadata,
        listed: Listed,
        info: LoadedClass,
        outer: Pair<Listed, LoadedClass>?,
        nonStableMarks: Set<String>,
    ): Map<String, Set<String>> {
        val named = linkedMapOf<String, Set<String>>()
        val container: KmDeclarationContainer = when (metadata) {
            is KotlinClassMetadata.Class -> metadata.kmClass.also {
                named += stableClassTypes(listed.name, it, listed.members, info.annotations, nonStableMarks)
            }
            is KotlinClassMetadata.FileFacade -> metadata.kmPackage
            is KotlinClassMetadata.MultiFileClassPart -> metadata.kmPackage
            else -> return emptyMap()
        }
        container.functions.filter { fn ->
            val sig = fn.signature?.toString()
            sig in listed.members && !info.annotations.methodHasNonStable(sig, nonStableMarks)
        }.forEach { fn ->
            named.merge("${listed.name}.${fn.name}", functionTypes(fn)) { a, b -> a + b }
        }
        container.properties.forEach { property ->
            stablePropertyEntry(property, listed, info, outer, nonStableMarks)?.let { (key, types) ->
                named.merge(key, types) { a, b -> a + b }
            }
        }
        return named
    }

    private fun stablePropertyEntry(
        property: KmProperty,
        listed: Listed,
        info: LoadedClass,
        outer: Pair<Listed, LoadedClass>?,
        nonStableMarks: Set<String>,
    ): Pair<String, Set<String>>? {
        val field = property.fieldSignature?.toString()
        val directListed = isDirectListed(property, listed.members)
        val outerFieldListed = outer != null && field != null && field in outer.first.members
        val listedMarks = listedMarksOf(property, listed.members, info.annotations, outer, nonStableMarks)
        if (listedMarks.isEmpty()) return null
        val synthetic = property.syntheticMethodForAnnotations?.toString()
        val propertyMarked = info.annotations.methodHasNonStable(synthetic, nonStableMarks) ||
            info.defaultImpls?.methodHasNonStable(synthetic, nonStableMarks) == true
        if (propertyMarked || listedMarks.all { it }) return null
        val owner = if (outerFieldListed && !directListed) outer.first.name else listed.name
        return "$owner.${property.name}" to propertyTypes(property)
    }

    private fun isDirectListed(property: KmProperty, members: Set<String>): Boolean =
        listOfNotNull(property.getterSignature, property.setterSignature, property.fieldSignature)
            .any { it.toString() in members }

    private fun listedMarksOf(
        property: KmProperty,
        members: Set<String>,
        annotations: ClassAnnotations,
        outer: Pair<Listed, LoadedClass>?,
        nonStableMarks: Set<String>,
    ): List<Boolean> = buildList {
        property.getterSignature?.toString()?.takeIf(members::contains)
            ?.let { add(annotations.methodHasNonStable(it, nonStableMarks)) }
        property.setterSignature?.toString()?.takeIf(members::contains)
            ?.let { add(annotations.methodHasNonStable(it, nonStableMarks)) }
        val field = property.fieldSignature?.toString()
        if (field != null && field in members) add(annotations.fieldHasNonStable(field, nonStableMarks))
        if (outer != null && field != null && field in outer.first.members) {
            add(outer.second.annotations.fieldHasNonStable(field, nonStableMarks))
        }
    }

    private fun stableClassTypes(
        owner: String,
        kmClass: KmClass,
        listed: Set<String>,
        annotations: ClassAnnotations,
        nonStableMarks: Set<String>,
    ): Map<String, Set<String>> = buildMap {
        put(
            "$owner.<class>",
            (kmClass.supertypes.flatMap(::typeNames) + kmClass.typeParameters.flatMap(::boundNames)).toSet(),
        )
        kmClass.constructors.filter { ctor ->
            val sig = ctor.signature?.toString()
            sig in listed && !annotations.methodHasNonStable(sig, nonStableMarks)
        }.forEach { ctor ->
            put("$owner.${ctor.signature}", ctor.valueParameters.flatMap(::parameterNames).toSet())
        }
    }

    /** The `@kotlin.Metadata` of a compiled class, read with ASM so that the class is never loaded. */
    fun metadataOf(bytes: ByteArray): KotlinClassMetadata? {
        val values = mutableMapOf<String, Any>()
        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? =
                    if (descriptor == "Lkotlin/Metadata;") MetadataVisitor(values) else null
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
        if (values.isEmpty()) return null
        @Suppress("UNCHECKED_CAST")
        val metadata = Metadata(
            kind = values["k"] as Int?,
            metadataVersion = values["mv"] as IntArray?,
            data1 = (values["d1"] as List<String>?)?.toTypedArray(),
            data2 = (values["d2"] as List<String>?)?.toTypedArray(),
            extraString = values["xs"] as String?,
            packageName = values["pn"] as String?,
            extraInt = values["xi"] as Int?,
        )
        return KotlinClassMetadata.readStrict(metadata)
    }

    private class MetadataVisitor(private val values: MutableMap<String, Any>) : AnnotationVisitor(Opcodes.ASM9) {
        override fun visit(name: String, value: Any) {
            values[name] = value
        }

        override fun visitArray(name: String): AnnotationVisitor {
            val items = mutableListOf<String>()
            values[name] = items
            return object : AnnotationVisitor(Opcodes.ASM9) {
                override fun visit(name: String?, value: Any) {
                    items += value as String
                }
            }
        }
    }

    /** The types each listed member of [metadata] names, keyed by `owner.member`; the class itself as `<class>`. */
    private fun namedTypes(
        metadata: KotlinClassMetadata,
        listed: Listed,
        outer: Listed?,
    ): Map<String, Set<String>> {
        val named = linkedMapOf<String, Set<String>>()
        val container: KmDeclarationContainer = when (metadata) {
            is KotlinClassMetadata.Class -> metadata.kmClass.also {
                named += classTypes(listed.name, it, listed.members)
            }
            is KotlinClassMetadata.FileFacade -> metadata.kmPackage
            is KotlinClassMetadata.MultiFileClassPart -> metadata.kmPackage
            else -> return emptyMap()
        }
        container.functions.filter { it.signature?.toString() in listed.members }.forEach { fn ->
            named.merge("${listed.name}.${fn.name}", functionTypes(fn)) { a, b -> a + b }
        }
        container.properties.forEach { property ->
            listedPropertyEntry(property, listed, outer)?.let { (key, types) ->
                named.merge(key, types) { a, b -> a + b }
            }
        }
        return named
    }

    private fun listedPropertyEntry(
        property: KmProperty,
        listed: Listed,
        outer: Listed?,
    ): Pair<String, Set<String>>? {
        val field = property.fieldSignature?.toString()
        val directListed = isDirectListed(property, listed.members)
        val outerFieldListed = outer != null && field != null && field in outer.members
        if (!directListed && !outerFieldListed) return null
        val owner = if (outerFieldListed && !directListed) outer.name else listed.name
        return "$owner.${property.name}" to propertyTypes(property)
    }

    /** A class's supertypes and type parameter bounds as `<class>`, and each listed constructor's parameters. */
    private fun classTypes(owner: String, kmClass: KmClass, listed: Set<String>): Map<String, Set<String>> = buildMap {
        put(
            "$owner.<class>",
            (kmClass.supertypes.flatMap(::typeNames) + kmClass.typeParameters.flatMap(::boundNames)).toSet(),
        )
        kmClass.constructors.filter { it.signature?.toString() in listed }.forEach { constructor ->
            put("$owner.${constructor.signature}", constructor.valueParameters.flatMap(::parameterNames).toSet())
        }
    }

    private fun functionTypes(function: KmFunction): Set<String> = buildSet {
        function.receiverParameterType?.let { addAll(typeNames(it)) }
        function.valueParameters.forEach { addAll(parameterNames(it)) }
        function.typeParameters.forEach { addAll(boundNames(it)) }
        addAll(typeNames(function.returnType))
    }

    private fun propertyTypes(property: KmProperty): Set<String> = buildSet {
        property.receiverParameterType?.let { addAll(typeNames(it)) }
        property.typeParameters.forEach { addAll(boundNames(it)) }
        addAll(typeNames(property.returnType))
    }

    private fun parameterNames(parameter: KmValueParameter): List<String> =
        typeNames(parameter.type) + parameter.varargElementType?.let(::typeNames).orEmpty()

    private fun boundNames(parameter: KmTypeParameter): List<String> = parameter.upperBounds.flatMap(::typeNames)

    /** The classes [type] names, its arguments' and its flexible upper bound's included, as JVM names. */
    private fun typeNames(type: KmType): List<String> = buildList {
        (type.classifier as? KmClassifier.Class)?.let { add(it.name.replace('.', '$')) }
        type.arguments.forEach { projection -> projection.type?.let { addAll(typeNames(it)) } }
        type.outerType?.let { addAll(typeNames(it)) }
        type.flexibleTypeUpperBound?.let { addAll(typeNames(it.type)) }
    }
}
