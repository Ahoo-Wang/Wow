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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.archfixture.BorrowedMonitorSlice
import me.ahoo.wow.runtime.archfixture.CountedSlice
import me.ahoo.wow.runtime.archfixture.DefaultedFriendSlice
import me.ahoo.wow.runtime.archfixture.FriendSlice
import me.ahoo.wow.runtime.archfixture.GenericLockSlice
import me.ahoo.wow.runtime.archfixture.PassedOnLockSlice
import me.ahoo.wow.runtime.archfixture.PortSlice
import me.ahoo.wow.runtime.archfixture.SameFileSlice
import me.ahoo.wow.runtime.archfixture.SliceCount
import me.ahoo.wow.runtime.archfixture.SliceOwner
import me.ahoo.wow.runtime.archfixture.SlicePort
import me.ahoo.wow.runtime.archfixture.UnrelatedConsumer
import me.ahoo.wow.runtime.archfixture.alpha.Alpha
import me.ahoo.wow.runtime.archfixture.beta.Beta
import me.ahoo.wow.runtime.archfixture.entry.Entry
import me.ahoo.wow.runtime.archfixture.leaf.Leaf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class RuntimeStructureRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    private val storeDir: File = File(repositoryRoot, RuntimeStructureRules.STORE)

    /** Imported by class, never by path: they are in the runtime's package and in no output of the runtime. */
    private val fixtures: JavaClasses by lazy {
        ClassFileImporter().importClasses(
            SliceOwner::class.java,
            SlicePort::class.java,
            SliceCount::class.java,
            SameFileSlice::class.java,
            FriendSlice::class.java,
            DefaultedFriendSlice::class.java,
            BorrowedMonitorSlice::class.java,
            PassedOnLockSlice::class.java,
            PortSlice::class.java,
            GenericLockSlice::class.java,
            CountedSlice::class.java,
            UnrelatedConsumer::class.java,
        )
    }

    @Test
    fun `runtime package cycles should match the shrinking-only ArchUnit store`() {
        val classes = RuntimeStructureRules.importRuntimeClasses(repositoryRoot)
        classes.isEmpty().assert().isFalse()
        RuntimeStructureRules.checkFrozen(RuntimeStructureRules.packageCyclesRule(), classes, storeDir)
    }

    @Test
    fun `runtime node composition root should match the shrinking-only ArchUnit store`() {
        val classes = RuntimeStructureRules.importRuntimeClasses(repositoryRoot)
        RuntimeStructureRules.checkFrozen(RuntimeStructureRules.nodeIsCompositionRootRule(), classes, storeDir)
    }

    @Test
    fun `runtime borrowed monitor and friend slice constructors should match the shrinking-only ArchUnit store`() {
        val classes = RuntimeStructureRules.importRuntimeClasses(repositoryRoot)
        RuntimeStructureRules.checkFrozen(
            RuntimeStructureRules.noBorrowedMonitorOrFriendSliceRule(),
            classes,
            storeDir,
        )
    }

    @Test
    fun `borrowed locks and friend slices should be refused, ports, values and same-file helpers allowed`() {
        RuntimeStructureRules.noBorrowedMonitorOrFriendSliceRule().evaluate(fixtures).failureReport.details
            .map { it.substringAfter("archfixture.").substringBefore(".<init>") }
            .assert()
            .containsExactlyInAnyOrder(
                "FriendSlice",
                "DefaultedFriendSlice",
                "BorrowedMonitorSlice",
                "PassedOnLockSlice",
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

        RuntimeStructureRules.noBorrowedMonitorOrFriendSliceRule().evaluate(classes).failureReport.details
            .assert().isEmpty()
    }

    @Test
    fun `only the dependencies between packages that are part of a cycle should be refused`() {
        val classes = ClassFileImporter().importClasses(
            Entry::class.java,
            Alpha::class.java,
            Beta::class.java,
            Leaf::class.java,
        )
        RuntimeStructureRules.packageCyclesRule("me.ahoo.wow.runtime.archfixture.(*)..")
            .evaluate(classes).failureReport.details
            .assert()
            .containsExactlyInAnyOrder(
                "Slice alpha -> Slice beta participates in a package cycle",
                "Slice beta -> Slice alpha participates in a package cycle",
            )
    }

    @Test
    fun `checkFrozen should fail on new violations and on stale resolved entries`(@TempDir tempStore: File) {
        val rule = RuntimeStructureRules.noBorrowedMonitorOrFriendSliceRule()
        val checkFixtures = { RuntimeStructureRules.checkFrozen(rule, fixtures, tempStore) }

        // No store, then a store that does not hold the rule.
        assertThrows<AssertionError> { checkFixtures() }.message.assert().contains("no ArchUnit frozen store")
        File(tempStore, STORED_RULES).writeText("")
        assertThrows<AssertionError> { checkFixtures() }.message.assert().contains("has no entry for")

        RuntimeStructureRules.writeInitialStore(listOf(rule), fixtures, tempStore)
        checkFixtures()

        val frozen = tempStore.listFiles().orEmpty().single { it.name != STORED_RULES }
        val violations = frozen.readLines()
        val withResolved = (violations + "Constructor <Gone.<init>()> accepts a borrowed Object lock").joinToString(
            "\n"
        )
        frozen.writeText(withResolved)
        assertThrows<AssertionError> { checkFixtures() }.message.assert().contains("1 resolved/stale", "Gone.<init>()")
        frozen.readText().assert().isEqualTo(withResolved)

        frozen.writeText(violations.drop(1).joinToString("\n"))
        assertThrows<AssertionError> { checkFixtures() }.message.assert()
            .contains(violations.first())
            .doesNotContain(violations.last())
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
        const val STORED_RULES = "stored.rules"
    }
}
