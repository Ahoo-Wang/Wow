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

import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchRule
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.archfixture.JavaNodeBridge
import me.ahoo.wow.runtime.archfixture.NodeLambdaCaller
import me.ahoo.wow.runtime.archfixture.alpha.Alpha
import me.ahoo.wow.runtime.archfixture.beta.Beta
import me.ahoo.wow.runtime.archfixture.entry.Entry
import me.ahoo.wow.runtime.archfixture.leaf.Leaf
import me.ahoo.wow.runtime.node.archfixture.NodeTarget
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystems
import java.util.Properties

class RuntimeStructureRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    private val storeDir: File = File(repositoryRoot, RuntimeStructureRules.STORE)

    /** The rule of the runtime's packages, over those of the fixtures. */
    private val cycleRule: ArchRule =
        RuntimeStructureRules.packageCyclesRule("me.ahoo.wow.runtime.archfixture.(*)..")

    private val nodeRule: ArchRule = RuntimeStructureRules.nodeIsCompositionRootRule()

    /** Imported by class, never by path: they are in the runtime's package and in no output of the runtime. */
    private val fixtures: JavaClasses by lazy {
        ClassFileImporter().importClasses(
            Entry::class.java,
            Alpha::class.java,
            Beta::class.java,
            Leaf::class.java,
            JavaNodeBridge::class.java,
            NodeTarget::class.java,
        )
    }

    @Test
    fun `runtime package cycles should match the shrinking-only ArchUnit store`() {
        checkRuntimeStore(RuntimeStructureRules.packageCyclesRule())
    }

    @Test
    fun `runtime node composition root should match the shrinking-only ArchUnit store`() {
        checkRuntimeStore(nodeRule)
    }

    private fun checkRuntimeStore(rule: ArchRule) {
        val classes = RuntimeStructureRules.importRuntimeClasses(repositoryRoot)
        classes.isEmpty().assert().isFalse()
        RuntimeStructureRules.checkFrozen(rule, classes, storeDir, RuntimeStructureRules.frozenRules())
    }

    @Test
    fun `only the dependencies between packages that are part of a cycle should be refused`() {
        cycleRule.violations(fixtures)
            .assert()
            .containsExactlyInAnyOrder(
                "Slice alpha -> Slice beta participates in a package cycle",
                "Slice beta -> Slice alpha participates in a package cycle",
            )
    }

    @Test
    fun `a class and those the compiler makes of it should be refused as one edge between top-level classes`() {
        val caller = NodeLambdaCaller(NodeTarget())
        val types: List<Class<*>> =
            listOf(NodeLambdaCaller::class.java, caller.suspendLambda.javaClass, caller.anonymous.javaClass)
        types.map { it.name }.assert()
            .doesNotHaveDuplicates()
            .allMatch { it.startsWith(NodeLambdaCaller::class.java.name) }

        val edge = "me.ahoo.wow.runtime.archfixture.NodeLambdaCaller -> " +
            "me.ahoo.wow.runtime.node.archfixture.NodeTarget depends on me.ahoo.wow.runtime.node.."
        // Each of them alone makes the edge, and all of them together make it once.
        types.forEach { type ->
            nodeRule.violations(ClassFileImporter().importClasses(type)).assert().containsExactly(edge)
        }
        nodeRule.violations(ClassFileImporter().importClasses(types)).assert().containsExactly(edge)
    }

    @Test
    fun `runtime classes compiled from Java should be held to the rules beside Kotlin's`(@TempDir root: File) {
        root.writeCompiled("java", JavaNodeBridge::class.java)
        assertThrows<IllegalStateException> { RuntimeStructureRules.importRuntimeClasses(root) }

        root.writeCompiled("kotlin", NodeTarget::class.java)
        root.writeCompiled("kotlin", Leaf::class.java)
        nodeRule.violations(RuntimeStructureRules.importRuntimeClasses(root)).assert()
            .isNotEmpty()
            .allMatch { JavaNodeBridge::class.java.name in it }

        File(root, "$RUNTIME_CLASSES/java").deleteRecursively().assert().isTrue()
        nodeRule.violations(RuntimeStructureRules.importRuntimeClasses(root)).assert().isEmpty()
    }

    @Test
    fun `checkFrozen should fail on new violations and on stale resolved entries`(@TempDir store: File) {
        val checkFixtures = { RuntimeStructureRules.checkFrozen(cycleRule, fixtures, store) }

        // No store, then a store that does not hold the rule.
        assertThrows<AssertionError> { checkFixtures() }.message.assert().contains("no ArchUnit frozen store")
        File(store, STORED_RULES).writeText("")
        assertThrows<AssertionError> { checkFixtures() }.message.assert().contains("has no entry for")

        RuntimeStructureRules.writeInitialStore(listOf(cycleRule), fixtures, store)
        checkFixtures()

        val frozen = store.frozenFile(cycleRule)
        val violations = frozen.readLines()
        violations.assert().hasSize(2)
        frozen.writeLines(violations + RESOLVED)
        val before = store.texts()
        assertThrows<AssertionError> { checkFixtures() }.message.assert().contains("1 resolved/stale", RESOLVED)
        store.texts().assert().isEqualTo(before)

        frozen.writeLines(violations.drop(1))
        assertThrows<AssertionError> { checkFixtures() }.message.assert()
            .contains(violations.first())
            .doesNotContain(violations.last())
    }

    @Test
    fun `checkFrozen should report a new violation rather than a stale entry of the same rule`(@TempDir store: File) {
        RuntimeStructureRules.writeInitialStore(listOf(cycleRule), fixtures, store)
        val frozen = store.frozenFile(cycleRule)
        val violations = frozen.readLines()
        frozen.writeLines(violations.drop(1) + RESOLVED)
        val before = store.texts()

        assertThrows<AssertionError> { RuntimeStructureRules.checkFrozen(cycleRule, fixtures, store) }.message.assert()
            .contains(violations.first())
            .doesNotContain("resolved/stale", RESOLVED)
        store.texts().assert().isEqualTo(before)
    }

    @Test
    fun `a stored rule that no longer exists should be refused`(@TempDir store: File) {
        val rules = listOf(cycleRule)
        RuntimeStructureRules.writeInitialStore(rules, fixtures, store)
        RuntimeStructureRules.checkStoreKeys(store, rules)

        File(store, STORED_RULES).appendText("\nRETIRED\\:\\ a\\ rule=00000000-0000-0000-0000-000000000000\n")
        val before = store.texts()
        listOf(
            { RuntimeStructureRules.checkStoreKeys(store, rules) },
            { RuntimeStructureRules.checkFrozen(cycleRule, fixtures, store, rules) },
            { RuntimeStructureRules.tightenStore(rules, fixtures, store) },
        ).forEach { refused ->
            assertThrows<AssertionError> { refused() }.message.assert()
                .contains("RETIRED: a rule")
                .doesNotContain(cycleRule.description)
        }
        store.texts().assert().isEqualTo(before)
    }

    @Test
    fun `tightenStore should take resolved violations out`(@TempDir store: File) {
        assertThrows<AssertionError> { RuntimeStructureRules.tightenStore(listOf(cycleRule), fixtures, store) }
            .message.assert().contains("no ArchUnit frozen store")

        RuntimeStructureRules.writeInitialStore(listOf(cycleRule), fixtures, store)
        val frozen = store.frozenFile(cycleRule)
        val violations = frozen.readLines()
        frozen.writeLines(violations + RESOLVED)

        RuntimeStructureRules.tightenStore(listOf(cycleRule), fixtures, store)
        // What is left is in a new file, and the one it supersedes is gone.
        val tightened = store.frozenFile(cycleRule)
        tightened.readLines().assert().isEqualTo(violations)
        frozen.exists().assert().isFalse()
        store.texts().keys.assert().containsExactlyInAnyOrder(STORED_RULES, tightened.name)
        RuntimeStructureRules.checkFrozen(cycleRule, fixtures, store, listOf(cycleRule))

        // With nothing resolved it writes nothing.
        val before = store.texts()
        RuntimeStructureRules.tightenStore(listOf(cycleRule), fixtures, store)
        store.texts().assert().isEqualTo(before)
    }

    @Test
    fun `tightenStore should leave the previous store intact when a staged write fails`(@TempDir store: File) {
        val rules = listOf(cycleRule, nodeRule)
        RuntimeStructureRules.writeInitialStore(rules, fixtures, store)
        rules.map { store.frozenFile(it) }.forEach { it.writeLines(it.readLines() + RESOLVED) }
        val before = store.texts()

        val staged = mutableListOf<File>()
        assertThrows<IOException> {
            RuntimeStructureRules.tightenStore(
                rules,
                fixtures,
                store,
                writeViolations = { file, violations ->
                    // It fails after writing, so that the second file is there to be taken back as well.
                    file.writeLines(violations)
                    staged.add(file)
                    if (staged.size == 2) throw IOException("No space left on device")
                },
            )
        }
        staged.assert().hasSize(2)
        store.texts().assert().isEqualTo(before)
        rules.forEach { rule ->
            assertThrows<AssertionError> { RuntimeStructureRules.checkFrozen(rule, fixtures, store, rules) }
                .message.assert().contains("1 resolved/stale", RESOLVED)
        }

        // The same store tightens once the writes succeed.
        RuntimeStructureRules.tightenStore(rules, fixtures, store)
        rules.forEach { RuntimeStructureRules.checkFrozen(it, fixtures, store, rules) }
    }

    @Test
    fun `tightenStore should leave the previous store intact when its index cannot be replaced atomically`(
        @TempDir store: File,
        @TempDir elsewhere: File,
    ) {
        val rules = listOf(cycleRule, nodeRule)
        RuntimeStructureRules.writeInitialStore(rules, fixtures, store)
        rules.map { store.frozenFile(it) }.forEach { it.writeLines(it.readLines() + RESOLVED) }
        val before = store.texts()

        // The JDK refuses an atomic move into another file system provider, where a move that is not atomic succeeds.
        val archive = File(elsewhere, "store.zip").toPath()
        val failure = FileSystems.newFileSystem(archive, mapOf("create" to "true")).use { zip ->
            assertThrows<IOException> {
                RuntimeStructureRules.tightenStore(
                    rules,
                    fixtures,
                    store,
                    writeViolations = { file, violations -> file.writeLines(violations) },
                    moveFile = { staged, _ -> replaceFile(staged, zip.getPath("/$STORED_RULES")) },
                )
            }
        }
        failure.message.assert().contains("Cannot atomically replace", ":architecture:freezeRuntimeStructure")
        failure.cause.assert().isInstanceOf(AtomicMoveNotSupportedException::class.java)
        store.texts().assert().isEqualTo(before)
        rules.forEach { rule ->
            assertThrows<AssertionError> { RuntimeStructureRules.checkFrozen(rule, fixtures, store, rules) }
                .message.assert().contains("1 resolved/stale", RESOLVED)
        }
    }

    @Test
    fun `tightenStore should write nothing when any rule has a new violation`(@TempDir store: File) {
        val rules = listOf(cycleRule, nodeRule)
        RuntimeStructureRules.writeInitialStore(rules, fixtures, store)
        val cycles = store.frozenFile(cycleRule)
        val stored = cycles.readLines()
        stored.assert().hasSize(2)

        // A removal and a new violation of one rule.
        cycles.writeLines(stored.drop(1) + RESOLVED)
        store.assertRefused(rules, stored.first())

        // A removal of the first rule, and a new violation of the second.
        cycles.writeLines(stored + RESOLVED)
        val nodes = store.frozenFile(nodeRule)
        val added = nodes.readLines().first()
        nodes.writeLines(nodes.readLines().drop(1))
        store.assertRefused(rules, added)
    }

    private fun File.assertRefused(rules: List<ArchRule>, added: String) {
        val before = texts()
        assertThrows<AssertionError> { RuntimeStructureRules.tightenStore(rules, fixtures, this) }
            .message.assert().contains(added)
        texts().assert().isEqualTo(before)
    }

    private fun ArchRule.violations(classes: JavaClasses): List<String> = evaluate(classes).failureReport.details

    /** Puts the class file of [type] where the build of `core/runtime` leaves those of [language]. */
    private fun File.writeCompiled(language: String, type: Class<*>) {
        val path = "${type.name.replace('.', '/')}.class"
        val bytes = requireNotNull(type.classLoader.getResourceAsStream(path)).use { it.readBytes() }
        File(this, "$RUNTIME_CLASSES/$language/main/$path").apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }
    }

    /** The file in which this store keeps the violations of [rule]. */
    private fun File.frozenFile(rule: ArchRule): File {
        val stored = Properties()
        File(this, STORED_RULES).inputStream().use { stored.load(it) }
        return File(this, stored.getProperty(rule.description))
    }

    private fun File.writeLines(lines: List<String>) = writeText(lines.joinToString("\n"))

    private fun File.texts(): Map<String, String> = listFiles().orEmpty().associate { it.name to it.readText() }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
        const val STORED_RULES = "stored.rules"
        const val RUNTIME_CLASSES = "core/runtime/build/classes"
        const val RESOLVED = "Slice gone -> Slice alpha participates in a package cycle"
    }
}
