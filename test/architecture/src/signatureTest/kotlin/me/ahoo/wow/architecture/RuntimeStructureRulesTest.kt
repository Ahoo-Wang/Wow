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
import me.ahoo.wow.runtime.archfixture.BorrowedMonitorSlice
import me.ahoo.wow.runtime.archfixture.CapturedMonitorSlice
import me.ahoo.wow.runtime.archfixture.CapturedOwnerSlice
import me.ahoo.wow.runtime.archfixture.CountedSlice
import me.ahoo.wow.runtime.archfixture.DefaultedFriendSlice
import me.ahoo.wow.runtime.archfixture.FriendSlice
import me.ahoo.wow.runtime.archfixture.GenericLockSlice
import me.ahoo.wow.runtime.archfixture.JavaNodeBridge
import me.ahoo.wow.runtime.archfixture.MappedSlice
import me.ahoo.wow.runtime.archfixture.NamedLockSlice
import me.ahoo.wow.runtime.archfixture.NestedReaderSlice
import me.ahoo.wow.runtime.archfixture.OverloadedSlice
import me.ahoo.wow.runtime.archfixture.OwnedMonitorSlice
import me.ahoo.wow.runtime.archfixture.PassedOnLockSlice
import me.ahoo.wow.runtime.archfixture.PortSlice
import me.ahoo.wow.runtime.archfixture.SameFileSlice
import me.ahoo.wow.runtime.archfixture.SharedHelperSlice
import me.ahoo.wow.runtime.archfixture.SliceCount
import me.ahoo.wow.runtime.archfixture.SliceOwner
import me.ahoo.wow.runtime.archfixture.SlicePort
import me.ahoo.wow.runtime.archfixture.TalliedSlice
import me.ahoo.wow.runtime.archfixture.UnrelatedConsumer
import me.ahoo.wow.runtime.archfixture.ValidatedLockSlice
import me.ahoo.wow.runtime.archfixture.alpha.Alpha
import me.ahoo.wow.runtime.archfixture.beta.Beta
import me.ahoo.wow.runtime.archfixture.entry.Entry
import me.ahoo.wow.runtime.archfixture.leaf.Leaf
import me.ahoo.wow.runtime.archfixture.localMonitorSlice
import me.ahoo.wow.runtime.node.archfixture.NodeTarget
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties

class RuntimeStructureRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    private val storeDir: File = File(repositoryRoot, RuntimeStructureRules.STORE)

    private val sliceRule: ArchRule = RuntimeStructureRules.noBorrowedMonitorOrFriendSliceRule()

    private val nodeRule: ArchRule = RuntimeStructureRules.nodeIsCompositionRootRule()

    private val localSlice: Class<*> = localMonitorSlice(Any()).javaClass

    /** Imported by class, never by path: they are in the runtime's package and in no output of the runtime. */
    private val fixtures: JavaClasses by lazy {
        ClassFileImporter().importClasses(
            SliceOwner::class.java,
            SliceOwner.Tally::class.java,
            SliceOwner.Mapper::class.java,
            SliceOwner().slicingPort.javaClass,
            SlicePort::class.java,
            SliceCount::class.java,
            SameFileSlice::class.java,
            FriendSlice::class.java,
            DefaultedFriendSlice::class.java,
            OverloadedSlice::class.java,
            CapturedOwnerSlice::class.java,
            BorrowedMonitorSlice::class.java,
            PassedOnLockSlice::class.java,
            CapturedMonitorSlice::class.java,
            NestedReaderSlice::class.java,
            NestedReaderSlice.Reader::class.java,
            ValidatedLockSlice::class.java,
            localSlice,
            OwnedMonitorSlice::class.java,
            SharedHelperSlice::class.java,
            NamedLockSlice::class.java,
            PortSlice::class.java,
            GenericLockSlice::class.java,
            CountedSlice::class.java,
            TalliedSlice::class.java,
            MappedSlice::class.java,
            UnrelatedConsumer::class.java,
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

    @Test
    fun `runtime borrowed monitor and friend slice constructors should match the shrinking-only ArchUnit store`() {
        checkRuntimeStore(sliceRule)
    }

    private fun checkRuntimeStore(rule: ArchRule) {
        val classes = RuntimeStructureRules.importRuntimeClasses(repositoryRoot)
        classes.isEmpty().assert().isFalse()
        RuntimeStructureRules.checkFrozen(rule, classes, storeDir, RuntimeStructureRules.frozenRules())
    }

    @Test
    fun `borrowed locks and friend slices should be refused, owned locks, ports, values and same-file helpers allowed`() {
        sliceRule.violations(fixtures)
            .map { it.substringAfter("archfixture.").substringBefore(".<init>") }
            .assert()
            .containsExactlyInAnyOrder(
                "FriendSlice",
                "DefaultedFriendSlice",
                "OverloadedSlice",
                "CapturedOwnerSlice",
                "BorrowedMonitorSlice",
                "PassedOnLockSlice",
                "CapturedMonitorSlice",
                "NestedReaderSlice",
                "ValidatedLockSlice",
                localSlice.name.substringAfter("archfixture."),
            )
    }

    @Test
    fun `a call that leaves defaults out should count for the constructor it ends in alone`() {
        val classes = ClassFileImporter().importClasses(SliceOwner::class.java, OverloadedSlice::class.java)
        // Both begin with the parameters of the synthetic constructor the owner calls.
        classes[OverloadedSlice::class.java].constructors.map { ctor -> ctor.rawParameterTypes.map { it.simpleName } }
            .assert().contains(listOf("SliceOwner", "int"), listOf("SliceOwner", "int", "String"))

        sliceRule.violations(classes).assert().containsExactly(
            "Constructor <${OverloadedSlice::class.java.name}.<init>(${SliceOwner::class.java.name}, int, " +
                "java.lang.String)> accepts its concrete owner <${SliceOwner::class.java.name}>",
        )
    }

    @Test
    fun `classes the compiler passes their captured owner to should be allowed`() {
        val owner = SliceOwner()
        val anonymous = owner.anonymousPort.javaClass
        val inlined = owner.inlinedPort.javaClass
        // The lambda needs no import of its own: it is a method of SliceOwner.
        val classes = ClassFileImporter().importClasses(SliceOwner::class.java, anonymous, inlined)

        // What would make the inlined class a friend slice: it accepts its owner, and names another source file.
        listOf(anonymous, inlined).forEach { type ->
            classes[type].constructors.flatMap { it.rawParameterTypes }.map { it.name }
                .assert().contains(SliceOwner::class.java.name)
        }
        classes[inlined].source.flatMap { it.fileName }.get().assert().isEqualTo("Slices.kt")

        sliceRule.violations(classes).assert().isEmpty()
    }

    @Test
    fun `only the dependencies between packages that are part of a cycle should be refused`() {
        val classes = ClassFileImporter().importClasses(
            Entry::class.java,
            Alpha::class.java,
            Beta::class.java,
            Leaf::class.java,
        )
        RuntimeStructureRules.packageCyclesRule("me.ahoo.wow.runtime.archfixture.(*)..").violations(classes)
            .assert()
            .containsExactlyInAnyOrder(
                "Slice alpha -> Slice beta participates in a package cycle",
                "Slice beta -> Slice alpha participates in a package cycle",
            )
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
        val checkFixtures = { RuntimeStructureRules.checkFrozen(sliceRule, fixtures, store) }

        // No store, then a store that does not hold the rule.
        assertThrows<AssertionError> { checkFixtures() }.message.assert().contains("no ArchUnit frozen store")
        File(store, STORED_RULES).writeText("")
        assertThrows<AssertionError> { checkFixtures() }.message.assert().contains("has no entry for")

        RuntimeStructureRules.writeInitialStore(listOf(sliceRule), fixtures, store)
        checkFixtures()

        val frozen = store.frozenFile(sliceRule)
        val violations = frozen.readLines()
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
    fun `a stored rule that no longer exists should be refused`(@TempDir store: File) {
        val rules = listOf(sliceRule)
        RuntimeStructureRules.writeInitialStore(rules, fixtures, store)
        RuntimeStructureRules.checkStoreKeys(store, rules)

        File(store, STORED_RULES).appendText("\nRETIRED\\:\\ a\\ rule=00000000-0000-0000-0000-000000000000\n")
        val before = store.texts()
        listOf(
            { RuntimeStructureRules.checkStoreKeys(store, rules) },
            { RuntimeStructureRules.checkFrozen(sliceRule, fixtures, store, rules) },
            { RuntimeStructureRules.tightenStore(rules, fixtures, store) },
        ).forEach { refused ->
            assertThrows<AssertionError> { refused() }.message.assert()
                .contains("RETIRED: a rule")
                .doesNotContain(sliceRule.description)
        }
        store.texts().assert().isEqualTo(before)
    }

    @Test
    fun `tightenStore should take resolved violations out`(@TempDir store: File) {
        assertThrows<AssertionError> { RuntimeStructureRules.tightenStore(listOf(sliceRule), fixtures, store) }
            .message.assert().contains("no ArchUnit frozen store")

        RuntimeStructureRules.writeInitialStore(listOf(sliceRule), fixtures, store)
        val frozen = store.frozenFile(sliceRule)
        val violations = frozen.readLines()
        frozen.writeLines(violations + RESOLVED)

        RuntimeStructureRules.tightenStore(listOf(sliceRule), fixtures, store)
        frozen.readLines().assert().isEqualTo(violations)
        RuntimeStructureRules.checkFrozen(sliceRule, fixtures, store, listOf(sliceRule))
    }

    @Test
    fun `tightenStore should write nothing when any rule has a new violation`(@TempDir store: File) {
        val rules = listOf(sliceRule, nodeRule)
        val classes = ClassFileImporter().importClasses(
            BorrowedMonitorSlice::class.java,
            PassedOnLockSlice::class.java,
            JavaNodeBridge::class.java,
            NodeTarget::class.java,
        )
        RuntimeStructureRules.writeInitialStore(rules, classes, store)
        val slices = store.frozenFile(sliceRule)
        val stored = slices.readLines()
        stored.assert().hasSize(2)

        // A removal and a new violation of one rule.
        slices.writeLines(stored.drop(1) + RESOLVED)
        store.assertRefused(rules, classes, stored.first())

        // A removal of the first rule, and a new violation of the second.
        slices.writeLines(stored + RESOLVED)
        val nodes = store.frozenFile(nodeRule)
        val added = nodes.readLines().first()
        nodes.writeLines(nodes.readLines().drop(1))
        store.assertRefused(rules, classes, added)
    }

    private fun File.assertRefused(rules: List<ArchRule>, classes: JavaClasses, added: String) {
        val before = texts()
        assertThrows<AssertionError> { RuntimeStructureRules.tightenStore(rules, classes, this) }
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
        const val RESOLVED = "Constructor <Gone.<init>()> accepts a borrowed Object lock"
    }
}
