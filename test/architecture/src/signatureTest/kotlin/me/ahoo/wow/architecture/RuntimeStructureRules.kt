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
import com.tngtech.archunit.core.domain.JavaField
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.core.domain.JavaType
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

/**
 * ArchUnit structural rules for `core/runtime`, frozen with `FreezingArchRule` in shrinking-only mode.
 */
object RuntimeStructureRules {
    /** The committed store of the violations the runtime still has, relative to the repository root. */
    const val STORE = "test/architecture/src/signatureTest/resources/archunit_store"

    private const val RUNTIME = "me.ahoo.wow.runtime"
    private const val OBJECT = "java.lang.Object"

    /** The runtime's compiled classes, from Kotlin and, when it has any, from Java. */
    fun importRuntimeClasses(repositoryRoot: File): JavaClasses {
        val (kotlin, java) = listOf("kotlin", "java").map {
            File(repositoryRoot, "core/runtime/build/classes/$it/main")
        }
        check(kotlin.isDirectory) { "$kotlin does not exist: run ./gradlew :runtime:compileKotlin first." }
        return ClassFileImporter().importPaths(listOf(kotlin, java).filter { it.isDirectory }.map { it.toPath() })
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
     * that is resolved, and with [expectedRules] a stored rule that is none of them. It never writes to [storeDir];
     * [tightenStore] does.
     */
    fun checkFrozen(
        rule: ArchRule,
        classes: JavaClasses,
        storeDir: File,
        expectedRules: Collection<ArchRule>? = null,
    ) {
        requireStore(storeDir)
        expectedRules?.let { checkStoreKeys(storeDir, it) }
        FreezingArchRule.freeze(rule).persistIn(ShrinkingViolationStore(storeDir)).check(classes)
    }

    /** Fails when [storeDir] holds a rule that is none of [rules]: no rule reads its violations any more. */
    fun checkStoreKeys(storeDir: File, rules: Collection<ArchRule> = frozenRules()) {
        val stored = Properties()
        File(storeDir, STORED_RULES).inputStream().use { stored.load(it) }
        val retired = stored.stringPropertyNames() - rules.map { it.description }.toSet()
        if (retired.isNotEmpty()) {
            throw AssertionError(
                "ArchUnit frozen store $storeDir holds ${retired.size} rule(s) that no longer exist; delete each from " +
                    "$STORED_RULES with its file of violations:\n${retired.sorted().joinToString("\n")}",
            )
        }
    }

    /**
     * Takes the violations of [rules] that [classes] no longer have out of [storeDir]. It writes only after every rule
     * held: one new violation, whatever else is resolved, fails and leaves the files as they are.
     */
    fun tightenStore(rules: List<ArchRule>, classes: JavaClasses, storeDir: File) {
        requireStore(storeDir)
        checkStoreKeys(storeDir, rules)
        val store = TighteningViolationStore(storeDir)
        rules.forEach { FreezingArchRule.freeze(it).persistIn(store).check(classes) }
        store.persist()
    }

    /**
     * Writes the violations [classes] have now of each of [rules] to [storeDir], in place of those it held of them;
     * sorted, as the order of the import differs by file system. Only a test may: it takes new violations in.
     */
    internal fun writeInitialStore(rules: List<ArchRule>, classes: JavaClasses, storeDir: File) {
        val store = textStore(storeDir, allowCreation = true)
        rules.forEach { rule -> store.save(rule, rule.evaluate(classes).failureReport.details.sorted()) }
    }

    private fun requireStore(storeDir: File) {
        if (!File(storeDir, STORED_RULES).isFile) {
            throw AssertionError("There is no ArchUnit frozen store in $storeDir; restore the committed one.")
        }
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
                if (item.isAnonymousOrGenerated()) return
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
     * Whether the compiler, not the source, decides what the constructors accept: what an anonymous class captures. The
     * copy of an inline function's class names that function's source file, not its owner's.
     */
    private fun JavaClass.isAnonymousOrGenerated(): Boolean =
        isAnonymousClass || JavaModifier.SYNTHETIC in modifiers || "\$\$inlined\$" in name

    /**
     * Whether [ctor] takes more `Any` parameters than its class shows as properties. An `Any` that a class neither types
     * nor shows is of no use to it but for its identity, as a lock; data that is no lock gets a type or a getter.
     */
    private fun borrowsMonitor(ctor: JavaConstructor): Boolean {
        // The generic signature leaves out the parameters the compiler adds.
        val declared: List<JavaType> =
            if (ctor.parameterTypes.size == ctor.rawParameterTypes.size) ctor.parameterTypes else ctor.rawParameterTypes
        return declared.count { it.isObject() } >
            ctor.owner.fields.count { it.type.isObject() && ctor.owner.exposes(it) }
    }

    /** Declared as `Any`: a type parameter, which is only erased to `Object`, is no class. */
    private fun JavaType.isObject(): Boolean = this is JavaClass && name == OBJECT

    /** Whether [field] has a getter that is not private; an internal one's name ends in `$<module>`. */
    private fun JavaClass.exposes(field: JavaField): Boolean {
        val getter = "get" + field.name.replaceFirstChar { it.uppercaseChar() }
        return methods.any {
            it.name.substringBefore('$') == getter &&
                it.rawParameterTypes.isEmpty() &&
                JavaModifier.PRIVATE !in it.modifiers
        }
    }

    /** The concrete runtime classes [ctor] accepts from another source file which themselves call it. */
    private fun friendOwners(ctor: JavaConstructor): List<JavaClass> {
        val callers = callersOf(ctor).flatMap { it.withCapturedInstances() }.toSet()
        return ctor.rawParameterTypes.distinct().filter { owner ->
            owner.isConcreteRuntimeClass() && owner.sourceFile() != ctor.owner.sourceFile() && owner in callers
        }
    }

    /**
     * A call from a lambda's, an anonymous or an inner class is one of the instance around it, which it holds as
     * `this$0`. A nested class that holds none has no owner to pass on but one it is given.
     */
    private fun JavaClass.withCapturedInstances(): Sequence<JavaClass> =
        generateSequence(this) { type -> type.fields.firstOrNull { it.name.startsWith("this$") }?.rawType }

    /**
     * The classes that call [ctor], through its synthetic twins too: a call that leaves a default argument out, or that
     * passes a value class such as `Duration`, goes to the twin, which calls [ctor], and not to [ctor] itself.
     */
    private fun callersOf(ctor: JavaConstructor): List<JavaClass> {
        val twins = ctor.owner.constructors.filter { it.isSyntheticTwin() }
        val called = mutableSetOf(ctor)
        do {
            val origins = called.flatMap { it.callsOfSelf }.map { it.origin }
        } while (called.addAll(twins.filter { it in origins }))
        return called.flatMap { it.callsOfSelf }.map { it.originOwner }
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

private const val STORED_RULES = "stored.rules"

private fun storeProperties(storeDir: File, allowCreation: Boolean) = Properties().apply {
    setProperty("default.path", storeDir.absolutePath)
    setProperty("default.allowStoreCreation", allowCreation.toString())
    setProperty("default.allowStoreUpdate", "true")
}

private fun textStore(storeDir: File, allowCreation: Boolean = false) =
    TextFileBasedViolationStore().apply { initialize(storeProperties(storeDir, allowCreation)) }

/**
 * The text store of a directory, which `FreezingArchRule` only reads. It saves to its store when a rule is not in it
 * yet, which is refused here unless the rule holds, and when a stored violation is resolved ([narrow]).
 */
private abstract class ReadOnlyViolationStore(private val storeDir: File) : ViolationStore {
    private val delegate = TextFileBasedViolationStore()

    /** `FreezingArchRule` passes what `archunit.properties` says, which does not know the directory. */
    override fun initialize(properties: Properties) =
        delegate.initialize(storeProperties(storeDir, allowCreation = false))

    override fun contains(rule: ArchRule): Boolean = delegate.contains(rule)

    /** The file of a rule without violations reads as one blank line. */
    override fun getViolations(rule: ArchRule): List<String> = delegate.getViolations(rule).filter { it.isNotBlank() }

    override fun save(rule: ArchRule, violations: List<String>) {
        if (contains(rule)) return narrow(rule, violations)
        if (violations.isEmpty()) return
        throw AssertionError(
            "ArchUnit frozen store has no entry for '${rule.description}', which has ${violations.size} " +
                "violation(s) to fix:\n${violations.joinToString("\n")}",
        )
    }

    /** Of the stored violations of [rule] only [violations] are left. */
    protected abstract fun narrow(rule: ArchRule, violations: List<String>)
}

/** A resolved violation is a difference from the committed store: it fails, and the files stay as they are. */
private class ShrinkingViolationStore(storeDir: File) : ReadOnlyViolationStore(storeDir) {
    override fun narrow(rule: ArchRule, violations: List<String>) {
        val stale = getViolations(rule).toMutableList().apply { violations.forEach { remove(it) } }
        throw AssertionError(
            "ArchUnit frozen store has ${stale.size} resolved/stale violation(s) for '${rule.description}'; " +
                "run ./gradlew :architecture:freezeRuntimeStructure to take them out of archunit_store:\n" +
                stale.joinToString("\n"),
        )
    }
}

/** Keeps what is left of each rule's violations in memory until [persist] writes it. */
private class TighteningViolationStore(private val storeDir: File) : ReadOnlyViolationStore(storeDir) {
    private val narrowed = mutableMapOf<ArchRule, List<String>>()

    override fun narrow(rule: ArchRule, violations: List<String>) {
        narrowed[rule] = violations
    }

    fun persist() {
        val store = textStore(storeDir)
        narrowed.forEach { (rule, violations) -> store.save(rule, violations) }
    }
}

/** `:architecture:freezeRuntimeStructure`: tightens the store of the repository whose root is the one argument. */
fun main(args: Array<String>) {
    val repositoryRoot = File(args.single())
    RuntimeStructureRules.tightenStore(
        RuntimeStructureRules.frozenRules(),
        RuntimeStructureRules.importRuntimeClasses(repositoryRoot),
        File(repositoryRoot, RuntimeStructureRules.STORE),
    )
}
