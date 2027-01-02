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
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes
import com.tngtech.archunit.library.dependencies.Slice
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition
import com.tngtech.archunit.library.freeze.FreezingArchRule
import com.tngtech.archunit.library.freeze.TextFileBasedViolationStore
import com.tngtech.archunit.library.freeze.ViolationStore
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

/**
 * ArchUnit structural rules for `core/runtime`, frozen with `FreezingArchRule` in shrinking-only mode.
 */
object RuntimeStructureRules {
    /** The committed store of the violations the runtime still has, relative to the repository root. */
    const val STORE = "test/architecture/src/signatureTest/resources/archunit_store"

    private const val RUNTIME = "me.ahoo.wow.runtime"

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

    /** Each top-level class outside `node` and each one in it that it depends on are one violation. */
    fun nodeIsCompositionRootRule(): ArchRule =
        classes()
            .that().resideInAPackage("$RUNTIME..")
            .and().resideOutsideOfPackage("$RUNTIME.node..")
            .should(noDependencyOnNode())
            .`as`(
                "NODE_IS_COMPOSITION_ROOT: runtime packages outside node must not depend on $RUNTIME.node..",
            )

    /** The rules the store under [STORE] holds. */
    fun frozenRules(): List<ArchRule> = listOf(packageCyclesRule(), nodeIsCompositionRootRule())

    /**
     * Fails unless the violations of [rule] are the ones [storeDir] holds: a new one fails, and when there is none so
     * does a stored one that is resolved; with [expectedRules], first of all, a stored rule that is none of them. It
     * never writes to [storeDir]; [tightenStore] does.
     */
    fun checkFrozen(
        rule: ArchRule,
        classes: JavaClasses,
        storeDir: File,
        expectedRules: Collection<ArchRule>? = null,
    ) {
        requireStore(storeDir)
        expectedRules?.let { checkStoreKeys(storeDir, it) }
        val store = ShrinkingViolationStore(storeDir)
        FreezingArchRule.freeze(rule).persistIn(store).check(classes)
        store.failIfStale()
    }

    /** Fails when [storeDir] holds a rule that is none of [rules]: no rule reads its violations any more. */
    fun checkStoreKeys(storeDir: File, rules: Collection<ArchRule> = frozenRules()) {
        val retired = readStoredRules(storeDir).stringPropertyNames() - rules.map { it.description }.toSet()
        if (retired.isNotEmpty()) {
            throw AssertionError(
                "ArchUnit frozen store $storeDir holds ${retired.size} rule(s) that no longer exist; delete each from " +
                    "$STORED_RULES with its file of violations:\n${retired.sorted().joinToString("\n")}",
            )
        }
    }

    /**
     * Takes the violations of [rules] that [classes] no longer have out of [storeDir]. It writes only after every rule
     * held: one new violation, whatever else is resolved, fails and leaves the files as they are. So does a write that
     * fails: the rules are tightened all at once or not at all.
     */
    fun tightenStore(rules: List<ArchRule>, classes: JavaClasses, storeDir: File) {
        tightenStore(rules, classes, storeDir, ::writeViolationLines)
    }

    /**
     * [writeViolations] writes the violations that are left of one rule to a new file, and [moveFile] puts the new
     * index in the place of the old one; only a test passes its own.
     */
    internal fun tightenStore(
        rules: List<ArchRule>,
        classes: JavaClasses,
        storeDir: File,
        writeViolations: (File, List<String>) -> Unit,
        moveFile: (Path, Path) -> Unit = ::replaceFile,
    ) {
        requireStore(storeDir)
        checkStoreKeys(storeDir, rules)
        val store = TighteningViolationStore(storeDir, writeViolations, moveFile)
        rules.forEach { FreezingArchRule.freeze(it).persistIn(store).check(classes) }
        store.persist()
    }

    /**
     * Writes the violations [classes] have now of each of [rules] to [storeDir], in place of those it held of them;
     * sorted, as the order of the import differs by file system. Only a test may: it takes new violations in.
     */
    internal fun writeInitialStore(rules: List<ArchRule>, classes: JavaClasses, storeDir: File) {
        val store = TextFileBasedViolationStore().apply { initialize(storeProperties(storeDir, allowCreation = true)) }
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

    /**
     * Reports an edge between two top-level classes once, whichever of their nested, anonymous or lambda classes and
     * whichever signatures make it: compiler-generated names would change the frozen violations with every refactoring.
     */
    private fun noDependencyOnNode(): ArchCondition<JavaClass> =
        object : ArchCondition<JavaClass>("not depend on $RUNTIME.node..") {
            private val emitted = mutableSetOf<String>()

            override fun init(allObjectsToTest: Collection<JavaClass>) {
                emitted.clear()
            }

            override fun check(item: JavaClass, events: ConditionEvents) {
                val origin = item.topLevelName()
                item.directDependenciesFromSelf
                    .map { it.targetClass }
                    .filter { it.packageName == "$RUNTIME.node" || it.packageName.startsWith("$RUNTIME.node.") }
                    .map { it.topLevelName() }
                    .distinct()
                    .sorted()
                    .forEach { target ->
                        val message = "$origin -> $target depends on $RUNTIME.node.."
                        if (emitted.add(message)) events.add(SimpleConditionEvent.violated(item, message))
                    }
            }

            private fun JavaClass.topLevelName(): String = name.substringBefore('$')
        }
}

private const val STORED_RULES = "stored.rules"
private val UNESCAPED_LINE_BREAK = Regex("""(?<!\\)\n""")

private fun storeProperties(storeDir: File, allowCreation: Boolean) = Properties().apply {
    setProperty("default.path", storeDir.absolutePath)
    setProperty("default.allowStoreCreation", allowCreation.toString())
    setProperty("default.allowStoreUpdate", "true")
}

/** The index of the store: the file of violations by the description of its rule. */
private fun readStoredRules(storeDir: File) = Properties().apply {
    File(storeDir, STORED_RULES).inputStream().use { load(it) }
}

/** In the format of [TextFileBasedViolationStore]: a line for each violation, with embedded newlines escaped. */
private fun writeViolationLines(file: File, violations: List<String>) =
    file.writeText(violations.joinToString("\n", postfix = "\n") { it.replace("\n", "\\\n") })

private fun readViolationLines(file: File): List<String> =
    file.readText().replace("\r\n", "\n")
        .split(UNESCAPED_LINE_BREAK)
        .filter { it.isNotBlank() }
        .map { it.replace("\\\n", "\n") }

/** Puts [staged] in the place of [target] in one step, or fails: any other move could leave a store with no index. */
internal fun replaceFile(staged: Path, target: Path) {
    try {
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (e: AtomicMoveNotSupportedException) {
        throw IOException(
            "Cannot atomically replace $target on this filesystem; run :architecture:freezeRuntimeStructure on a " +
                "filesystem supporting atomic rename",
            e,
        )
    }
}

/**
 * The text store of a directory, which `FreezingArchRule` only reads. Reads `stored.rules` directly from [storeDir]
 * on each lookup so atomic index swaps are visible immediately (avoiding ArchUnit's process-wide path cache).
 */
private abstract class ReadOnlyViolationStore(private val storeDir: File) : ViolationStore {
    override fun initialize(properties: Properties) = Unit

    override fun contains(rule: ArchRule): Boolean = readStoredRules(storeDir).containsKey(rule.description)

    override fun getViolations(rule: ArchRule): List<String> {
        val fileName = requireNotNull(readStoredRules(storeDir).getProperty(rule.description)) {
            "ArchUnit frozen store $storeDir has no entry for '${rule.description}'."
        }
        return readViolationLines(File(storeDir, fileName))
    }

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

/**
 * A resolved violation is a difference from the committed store: it fails, and the files stay as they are. It fails in
 * [failIfStale], after the rule was checked: thrown from [narrow], it would hide the new violations of the same rule.
 */
private class ShrinkingViolationStore(storeDir: File) : ReadOnlyViolationStore(storeDir) {
    private var staleFailure: AssertionError? = null

    override fun narrow(rule: ArchRule, violations: List<String>) {
        val stale = getViolations(rule).toMutableList().apply { violations.forEach { remove(it) } }
        staleFailure = AssertionError(
            "ArchUnit frozen store has ${stale.size} resolved/stale violation(s) for '${rule.description}'; " +
                "once any new violations are fixed, run ./gradlew :architecture:freezeRuntimeStructure to take them " +
                "out of archunit_store:\n" +
                stale.joinToString("\n"),
        )
    }

    fun failIfStale() {
        staleFailure?.let { throw it }
    }
}

/** Keeps what is left of each rule's violations in memory until [persist] writes it. */
private class TighteningViolationStore(
    private val storeDir: File,
    private val writeViolations: (File, List<String>) -> Unit,
    private val moveFile: (Path, Path) -> Unit,
) : ReadOnlyViolationStore(storeDir) {
    private val narrowed = mutableMapOf<ArchRule, List<String>>()

    override fun narrow(rule: ArchRule, violations: List<String>) {
        narrowed[rule] = violations
    }

    /**
     * Writes each rule's violations to a new file, then replaces the index that names the files, which publishes all
     * of them in one step. A failure before that takes the new files back; the old ones go only after it.
     */
    fun persist() {
        if (narrowed.isEmpty()) return
        val stored = readStoredRules(storeDir)
        val staged = mutableListOf<File>()
        val superseded = mutableListOf<File>()
        try {
            narrowed.forEach { (rule, violations) ->
                val file = File(storeDir, UUID.randomUUID().toString())
                staged.add(file)
                writeViolations(file, violations.sorted())
                stored.getProperty(rule.description)?.let { superseded.add(File(storeDir, it)) }
                stored.setProperty(rule.description, file.name)
            }
            val stagedIndex = Files.createTempFile(storeDir.toPath(), "$STORED_RULES.", ".tmp").toFile()
            staged.add(stagedIndex)
            stagedIndex.outputStream().use { stored.store(it, "") }
            moveFile(stagedIndex.toPath(), File(storeDir, STORED_RULES).toPath())
        } catch (t: Throwable) {
            staged.forEach { it.delete() }
            throw t
        }
        superseded.forEach { it.delete() }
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
