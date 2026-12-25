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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.ADD_ITEM
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.addItem
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.compat.BaselineGate
import me.ahoo.wow.manifest.tools.compat.isWarned
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Compatibility gate rules for stable derived request ids (#10334):
 * - Renaming a command with its former name first in `@Alias`, and appending later former names, keeps derived ids.
 * - Changing the first alias (reordering, prepending, dropping, or adding a first alias to an unchanged name) breaks
 *   derived request id stability and is warned even when recorded.
 * - Removing a domain command beside a newly added domain command names the candidate and `@Alias` in the breaking
 *   description.
 */
class DerivedRequestCompatibilityTest {
    private fun compare(baseline: Manifest, current: Manifest) =
        ManifestCompatibility.compare(baseline, current)

    @Test
    fun `chained rename appending former names keeps the same derived name and is additive`() {
        val v1 = BASELINE
        val v2 = BASELINE.addItem { it.copyWith(name = "PutItem", aliases = listOf("AddItem")) }
        val v3 = BASELINE.addItem { it.copyWith(name = "InsertItem", aliases = listOf("AddItem", "PutItem")) }
        compare(v1, v2).failed.assert().isFalse()
        compare(v2, v3).failed.assert().isFalse()
        compare(v1, v3).failed.assert().isFalse()
        // Rewriting the first alias between simple and full form keeps the same derived name.
        val v3Full = BASELINE.addItem {
            it.copyWith(name = "InsertItem", aliases = listOf("shop.cart.AddItem", "PutItem"))
        }
        compare(v3, v3Full).changes.assert().isEmpty()
    }

    @Test
    fun `reordering or prepending aliases breaks derived request name and names which alias must stay first`() {
        val v2 = BASELINE.addItem { it.copyWith(name = "PutItem", aliases = listOf("AddItem")) }
        val reordered = BASELINE.addItem { it.copyWith(name = "InsertItem", aliases = listOf("PutItem", "AddItem")) }
        val result = compare(v2, reordered)
        result.failed.assert().isTrue()
        val change = result.changes.single { it.kind == ChangeKind.BREAKING }
        change.path.assert().isEqualTo("$CART.commands[InsertItem].aliases")
        change.description.assert().contains(
            "derived request name changed from shop.cart.AddItem to shop.cart.PutItem",
            "Keep \"AddItem\" first in @Alias",
        )
        change.isWarned.assert().isTrue()
    }

    @Test
    fun `dropping the first alias reports both alias removal and derived request name change`() {
        val v3 = BASELINE.addItem { it.copyWith(name = "InsertItem", aliases = listOf("AddItem", "PutItem")) }
        val dropped = BASELINE.addItem { it.copyWith(name = "InsertItem", aliases = listOf("PutItem")) }
        val result = compare(v3, dropped)
        result.failed.assert().isTrue()
        val descriptions = result.changes.filter { it.kind == ChangeKind.BREAKING }.map { it.description }
        descriptions.any { "alias AddItem removed" in it }.assert().isTrue()
        descriptions.any { "derived request name changed from shop.cart.AddItem to shop.cart.PutItem" in it }
            .assert().isTrue()
    }

    @Test
    fun `adding a first alias to an unchanged command breaks derived request name without suggesting self-alias`() {
        val withAlias = BASELINE.addItem { it.copyWith(aliases = listOf("Put")) }
        val result = compare(BASELINE, withAlias)
        result.failed.assert().isTrue()
        val breaking = result.changes.single { it.kind == ChangeKind.BREAKING }
        breaking.description.assert().contains(
            "derived request name changed from shop.cart.AddItem to shop.cart.Put",
            "Adding a first @Alias to an unchanged command",
        )
        breaking.description.assert().doesNotContain("Keep \"AddItem\" first in @Alias")
        breaking.isWarned.assert().isTrue()
    }

    @Test
    fun `removing a domain command beside a new domain command hints @Alias and duplicate commit risk`() {
        val renamedWithoutAlias = BASELINE.cart {
            it.copyWith(commands = (it.commands - ADD_ITEM) + ADD_ITEM.copyWith(name = "PutItem"))
        }
        val result = compare(BASELINE, renamedWithoutAlias)
        result.failed.assert().isTrue()
        val removed = result.changes.single { it.path == "$CART.commands[AddItem]" }
        removed.kind.assert().isEqualTo(ChangeKind.BREAKING)
        removed.description.assert().contains(
            "command removed",
            "if PutItem is AddItem renamed",
            "@Alias(\"AddItem\")",
            "commit twice",
        )
        // A mounted or system command added beside a removed domain command is not suggested as a rename candidate.
        val mountedAdded = BASELINE.cart {
            it.copyWith(commands = (it.commands - ADD_ITEM) + ADD_ITEM.copyWith(name = "MountedPut", mounted = true))
        }
        compare(BASELINE, mountedAdded).changes.single { it.path == "$CART.commands[AddItem]" }.description
            .assert().isEqualTo("command removed")
        // A command added that already matches another baseline command via @Alias is not suggested as a candidate.
        val secondCmd = ADD_ITEM.copyWith(name = "RemoveItem")
        val twoCmds = BASELINE.cart { it.copyWith(commands = it.commands + secondCmd) }
        val oneRenamedOneRemoved = twoCmds.cart {
            it.copyWith(
                commands = (it.commands - ADD_ITEM - secondCmd) +
                    secondCmd.copyWith(name = "DropItem", aliases = listOf("RemoveItem")),
            )
        }
        compare(twoCmds, oneRenamedOneRemoved).changes.single { it.path == "$CART.commands[AddItem]" }.description
            .assert().isEqualTo("command removed")
        // Removing an already-aliased command beside a new one preserves existing aliases first in the @Alias hint.
        val v2 = BASELINE.addItem { it.copyWith(name = "PutItem", aliases = listOf("AddItem")) }
        val v3ForgotAlias = v2.cart {
            it.copyWith(
                commands = it.commands.filterNot { c -> c.name == "PutItem" } +
                    ADD_ITEM.copyWith(name = "InsertItem"),
            )
        }
        compare(v2, v3ForgotAlias).changes.single { it.path == "$CART.commands[PutItem]" }.description
            .assert().contains("if InsertItem is PutItem renamed", "@Alias(\"AddItem\", \"PutItem\")")
    }

    @Test
    fun `mounted commands are checked for derived request name stability and rename hints while system commands are skipped`() {
        val mountedBefore = BASELINE.addItem { it.copyWith(mounted = true) }
        val mountedAfter = mountedBefore.addItem { it.copyWith(aliases = listOf("OldMounted")) }
        val mountedResult = compare(mountedBefore, mountedAfter)
        mountedResult.failed.assert().isTrue()
        val mountedDescription = mountedResult.changes.single { it.kind == ChangeKind.BREAKING }.description
        mountedDescription.assert().contains(
            "derived request name changed from shop.cart.AddItem to shop.cart.OldMounted",
            "retried service routes derive new request ids",
        ).doesNotContain("redelivered commits")
        val mountedRemovedBesideNew = mountedBefore.cart {
            it.copyWith(
                commands = (it.commands - ADD_ITEM.copyWith(mounted = true)) +
                    ADD_ITEM.copyWith(name = "ModernImport", mounted = true),
            )
        }
        compare(mountedBefore, mountedRemovedBesideNew).changes.single { it.path == "$CART.commands[AddItem]" }
            .description.assert().contains(
                "if ModernImport is AddItem renamed",
                "@Alias(\"AddItem\")",
                "clients and retried service routes",
            ).doesNotContain("redelivered sagas")
        val systemBefore = BASELINE.addItem { it.copyWith(system = true) }
        val systemAfter = systemBefore.addItem { it.copyWith(aliases = listOf("OldSystem")) }
        compare(systemBefore, systemAfter).changes.filter { it.kind == ChangeKind.BREAKING }.assert().isEmpty()
    }

    @Test
    fun `BaselineGate warns of derived request name change even when recording a breaking baseline`(
        @TempDir dir: Path,
    ) {
        val baselineFile = dir.resolve("baseline.json").toFile()
        val manifestFile = dir.resolve("manifest.json").toFile()
        val reportFile = dir.resolve("report.txt").toFile()
        val v2 = BASELINE.addItem { it.copyWith(name = "PutItem", aliases = listOf("AddItem")) }
        val reordered = BASELINE.addItem { it.copyWith(name = "InsertItem", aliases = listOf("PutItem", "AddItem")) }
        val warnings = mutableListOf<String>()
        ManifestJson.write(v2, manifestFile)
        BaselineGate.record(
            manifest = manifestFile,
            baseline = baselineFile,
            allowBreaking = false,
            report = reportFile,
            owner = ":shop",
            classpath = emptyList(),
            discardHistory = false,
            warn = { warnings += it },
        )
        ManifestJson.write(reordered, manifestFile)
        BaselineGate.record(
            manifest = manifestFile,
            baseline = baselineFile,
            allowBreaking = true,
            report = reportFile,
            owner = ":shop",
            classpath = emptyList(),
            discardHistory = false,
            warn = { warnings += it },
        )
        warnings.any { "derived request name changed from shop.cart.AddItem to shop.cart.PutItem" in it }
            .assert().isTrue()
    }
}
