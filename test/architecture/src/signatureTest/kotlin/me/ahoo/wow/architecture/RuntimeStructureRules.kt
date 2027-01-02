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

import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaConstructor
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.library.dependencies.Slice
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition
import com.tngtech.archunit.library.freeze.FreezingArchRule
import com.tngtech.archunit.library.freeze.TextFileBasedViolationStore
import com.tngtech.archunit.library.freeze.ViolationStore
import java.io.File
import java.util.Properties
import kotlin.metadata.KmClassifier
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.signature

/**
 * ArchUnit structural rules for `core/runtime`, frozen with `FreezingArchRule` in shrinking-only mode.
 */
object RuntimeStructureRules {
    /** The committed store of the violations the runtime still has, relative to the repository root. */
    const val STORE = "test/architecture/src/signatureTest/resources/archunit_store"

    private const val RUNTIME = "me.ahoo.wow.runtime"
    private const val OBJECT = "java.lang.Object"
    private val LOCK_NAME = Regex("(?i).*(lock|monitor).*")

    fun importRuntimeClasses(repositoryRoot: File): JavaClasses {
        val classesDir = File(repositoryRoot, "core/runtime/build/classes/kotlin/main")
        check(classesDir.isDirectory) { "$classesDir does not exist: run ./gradlew :runtime:compileKotlin first." }
        return ClassFileImporter().importPath(classesDir.toPath())
    }

    /** The packages that [pattern] captures are the slices; each dependency between two in a cycle is one violation. */
    fun packageCyclesRule(pattern: String = "$RUNTIME.(*).."): ArchRule =
        SlicesRuleDefinition.slices()
            .matching(pattern)
            .should(noCyclicSliceDependencies())
            .`as`("PACKAGE_CYCLES: runtime top-level feature packages must be free of dependency cycles")

    fun nodeIsCompositionRootRule(): ArchRule =
        noClasses()
            .that().resideInAPackage("$RUNTIME..")
            .and().resideOutsideOfPackage("$RUNTIME.node..")
            .should().dependOnClassesThat().resideInAPackage("$RUNTIME.node..")
            .`as`(
                "NODE_IS_COMPOSITION_ROOT: runtime packages outside node must not depend on $RUNTIME.node..",
            )

    fun noBorrowedMonitorOrFriendSliceRule(): ArchRule =
        classes()
            .that().resideInAPackage("$RUNTIME..")
            .should(noBorrowedMonitorOrFriendSliceCondition())
            .`as`(
                "NO_BORROWED_MONITOR_OR_FRIEND_SLICE: runtime classes must not accept borrowed Object locks or " +
                    "concrete owner slices constructed with this",
            )

    /** The rules the store under [STORE] holds. */
    fun frozenRules(): List<ArchRule> =
        listOf(packageCyclesRule(), nodeIsCompositionRootRule(), noBorrowedMonitorOrFriendSliceRule())

    /**
     * Fails unless the violations of [rule] are the ones [storeDir] holds: a new one fails, and so does a stored one
     * that is resolved. It never writes to [storeDir]; [writeInitialStore] does.
     */
    fun checkFrozen(rule: ArchRule, classes: JavaClasses, storeDir: File) {
        if (!File(storeDir, "stored.rules").isFile) {
            throw AssertionError("There is no ArchUnit frozen store in $storeDir; $REFREEZE")
        }
        FreezingArchRule.freeze(rule).persistIn(ShrinkingViolationStore(storeDir)).check(classes)
    }

    /**
     * Writes the violations [classes] have now of each of [rules] to [storeDir], in place of those it held of them;
     * sorted, as the order of the import differs by file system.
     */
    fun writeInitialStore(rules: List<ArchRule>, classes: JavaClasses, storeDir: File) {
        val store = TextFileBasedViolationStore().apply { initialize(storeProperties(storeDir, allowCreation = true)) }
        rules.forEach { rule -> store.save(rule, rule.evaluate(classes).failureReport.details.sorted()) }
    }

    /**
     * Reports the dependencies between slices that are part of a cycle, not the cycles: ArchUnit's `beFreeOfCycles()`
     * stops at 100 of those, so it misses what comes after, and which 100 it reports depends on the import order.
     */
    private fun noCyclicSliceDependencies(): ArchCondition<Slice> =
        object : ArchCondition<Slice>("have no dependency that is part of a cycle") {
            private var targetsBySlice: Map<Slice, Set<Slice>> = emptyMap()

            override fun init(allObjectsToTest: Collection<Slice>) {
                val ownerOf: Map<JavaClass, Slice> =
                    allObjectsToTest.flatMap { slice -> slice.map { it to slice } }.toMap()
                targetsBySlice = allObjectsToTest.associateWith { slice ->
                    // Not `- slice`: a slice is a set of classes, and `-` would take those out instead of the slice.
                    slice.dependenciesFromSelf.mapNotNull { ownerOf[it.targetClass] }.filter { it != slice }.toSet()
                }
            }

            override fun check(item: Slice, events: ConditionEvents) {
                targetsBySlice.getValue(item)
                    .filter { target -> reaches(target, item) }
                    .sortedBy { it.description }
                    .forEach { target ->
                        val edge = "${item.description} -> ${target.description}"
                        events.add(SimpleConditionEvent.violated(item, "$edge participates in a package cycle"))
                    }
            }

            private fun reaches(from: Slice, to: Slice): Boolean {
                val seen = mutableSetOf(from)
                val pending = ArrayDeque(seen)
                while (pending.isNotEmpty()) {
                    val slice = pending.removeFirst()
                    if (slice == to) return true
                    targetsBySlice.getValue(slice).filterTo(pending) { seen.add(it) }
                }
                return false
            }
        }

    private fun noBorrowedMonitorOrFriendSliceCondition(): ArchCondition<JavaClass> =
        object : ArchCondition<JavaClass>("accept no borrowed Object lock and no concrete owner that constructs them") {
            override fun check(item: JavaClass, events: ConditionEvents) {
                if (item.isLocalOrGenerated()) return
                item.constructors.filterNot { it.isSyntheticTwin() }.forEach { ctor ->
                    val accepted = friendOwners(ctor).map { "its concrete owner <${it.name}>" } +
                        listOf("a borrowed Object lock").filter { borrowsMonitor(ctor) }
                    accepted.forEach {
                        events.add(SimpleConditionEvent.violated(item, "Constructor <${ctor.fullName}> accepts $it"))
                    }
                }
            }
        }

    /**
     * Whether the compiler, not the source, decides what the constructors accept: the owner a class inside a function
     * captures. The copy of an inline function's class names that function's source file, not its owner's.
     */
    private fun JavaClass.isLocalOrGenerated(): Boolean =
        isAnonymousClass || isLocalClass || JavaModifier.SYNTHETIC in modifiers || "\$\$inlined\$" in name

    /** A type parameter's erasure to `Object` is no lock: only a parameter declared as `Any` counts. */
    private fun borrowsMonitor(ctor: JavaConstructor): Boolean =
        ctor.parameterTypes.any { it is JavaClass && it.name == OBJECT } &&
            (holdsMonitor(ctor.owner) || namesMonitor(ctor))

    private fun holdsMonitor(type: JavaClass): Boolean = type.fields.any { field ->
        JavaModifier.STATIC !in field.modifiers && field.rawType.name == OBJECT && LOCK_NAME.matches(field.name)
    }

    /** Whether Kotlin's metadata names an `Any` parameter of [ctor] a lock: one it passes on is in no field. */
    private fun namesMonitor(ctor: JavaConstructor): Boolean {
        val source = ctor.owner.source.orElse(null) ?: return false
        val metadata = KotlinSignatureRules.metadataOf(source.uri.toURL().readBytes()) as? KotlinClassMetadata.Class
        return metadata?.kmClass?.constructors.orEmpty()
            .filter { it.signature?.toString() == ctor.name + ctor.descriptor }
            .flatMap { it.valueParameters }
            .any { it.type.classifier == KmClassifier.Class("kotlin/Any") && LOCK_NAME.matches(it.name) }
    }

    /** The concrete runtime classes [ctor] accepts from another source file which calls it. */
    private fun friendOwners(ctor: JavaConstructor): List<JavaClass> {
        val callers = callersOf(ctor)
        return ctor.rawParameterTypes.distinct().filter { owner ->
            owner.isConcreteRuntimeClass() &&
                owner.sourceFile() != ctor.owner.sourceFile() &&
                callers.any { it == owner || it.sourceFile() == owner.sourceFile() }
        }
    }

    /**
     * The classes that call [ctor], through its synthetic twins too: a call that leaves a default argument out, or that
     * passes a value class such as `Duration`, goes to the twin and not to [ctor] itself.
     */
    private fun callersOf(ctor: JavaConstructor): List<JavaClass> {
        val parameters = ctor.rawParameterTypes.map { it.name }
        val twins = ctor.owner.constructors.filter { candidate ->
            candidate.isSyntheticTwin() &&
                candidate.rawParameterTypes.map { it.name }.take(parameters.size) == parameters
        }
        return (twins + ctor).flatMap { it.callsOfSelf }.map { it.originOwner }
    }

    private fun JavaConstructor.isSyntheticTwin(): Boolean =
        JavaModifier.SYNTHETIC in modifiers ||
            rawParameterTypes.lastOrNull()?.name == "kotlin.jvm.internal.DefaultConstructorMarker"

    private fun JavaClass.isConcreteRuntimeClass(): Boolean =
        packageName.startsWith(RUNTIME) &&
            !isInterface && !isEnum && !isAnnotation &&
            JavaModifier.ABSTRACT !in modifiers &&
            !isAnnotatedWith("kotlin.jvm.JvmInline")

    /** The source file a class is compiled from, with its package; `null` for a class ArchUnit did not import. */
    private fun JavaClass.sourceFile(): String? =
        source.flatMap { it.fileName }.map { "$packageName/$it" }.orElse(null)
}

private const val REFREEZE =
    "run ./gradlew :architecture:freezeRuntimeStructure and review what it changes in archunit_store"

private fun storeProperties(storeDir: File, allowCreation: Boolean) = Properties().apply {
    setProperty("default.path", storeDir.absolutePath)
    setProperty("default.allowStoreCreation", allowCreation.toString())
    setProperty("default.allowStoreUpdate", "true")
}

/**
 * The text store of a directory, read only. `FreezingArchRule` saves to its store when a rule is not in it yet and when
 * a stored violation is resolved: each is a difference from the committed store, which fails the test and leaves the
 * files as they are. A rule that holds needs no entry.
 */
private class ShrinkingViolationStore(private val storeDir: File) : ViolationStore {
    private val delegate = TextFileBasedViolationStore()

    /** `FreezingArchRule` passes what `archunit.properties` says, which does not know the directory. */
    override fun initialize(properties: Properties) =
        delegate.initialize(storeProperties(storeDir, allowCreation = false))

    override fun contains(rule: ArchRule): Boolean = delegate.contains(rule)

    /** The file of a rule without violations reads as one blank line. */
    override fun getViolations(rule: ArchRule): List<String> = delegate.getViolations(rule).filter { it.isNotBlank() }

    override fun save(rule: ArchRule, violations: List<String>) {
        if (!contains(rule)) {
            if (violations.isEmpty()) return
            throw AssertionError(
                "ArchUnit frozen store has no entry for '${rule.description}', which has ${violations.size} " +
                    "violation(s); $REFREEZE:\n${violations.joinToString("\n")}",
            )
        }
        val stale = getViolations(rule).toMutableList().apply { violations.forEach { remove(it) } }
        throw AssertionError(
            "ArchUnit frozen store has ${stale.size} resolved/stale violation(s) for '${rule.description}'; " +
                "tighten archunit_store ($REFREEZE):\n${stale.joinToString("\n")}",
        )
    }
}

/** `:architecture:freezeRuntimeStructure`: writes the frozen store of the repository whose root is the one argument. */
fun main(args: Array<String>) {
    val repositoryRoot = File(args.single())
    RuntimeStructureRules.writeInitialStore(
        RuntimeStructureRules.frozenRules(),
        RuntimeStructureRules.importRuntimeClasses(repositoryRoot),
        File(repositoryRoot, RuntimeStructureRules.STORE),
    )
}
