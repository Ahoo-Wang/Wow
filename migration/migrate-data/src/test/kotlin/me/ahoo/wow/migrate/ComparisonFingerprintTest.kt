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

package me.ahoo.wow.migrate

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId

class ComparisonFingerprintTest {
    @TempDir
    lateinit var directory: Path

    private fun config(root: Path = directory) = MigrationConfig(
        map = root.resolve("migration-map.json").toString(),
        manifests = listOf(root.resolve("manifest.json").toString()),
        source = SourceConfig("mongodb://localhost", "nine_x"),
        target = TargetConfig(type = "postgres", jdbcUrl = "jdbc:postgresql://localhost/v10"),
        classpath = listOf(root.resolve("lib").toString()),
    )

    private fun fingerprint(
        config: MigrationConfig = config(),
        sample: Int = 100,
        zone: ZoneId = ZoneId.of("UTC"),
        tool: Path? = directory.resolve("tool"),
        stores: StoreIdentities = StoreIdentities(mapOf("order_event_stream" to "source"), "target"),
    ) = ComparisonFingerprint.of(config, sample, stores, zone, tool)

    private fun write(path: Path, text: String) {
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
    }

    private fun files(root: Path) {
        write(root.resolve("migration-map.json"), "{}")
        write(root.resolve("manifest.json"), "{}")
        write(root.resolve("lib/models.jar"), "models")
        write(root.resolve("lib/classes/State.class"), "state")
        write(root.resolve("tool/migrate-data.jar"), "tool")
    }

    @Test
    fun `the same inputs give the same fingerprint, wherever they are`() {
        files(directory)
        val first = fingerprint()
        fingerprint().assert().isEqualTo(first).hasSize(64)
        val elsewhere = directory.resolve("elsewhere")
        files(elsewhere)
        fingerprint(config(elsewhere), tool = elsewhere.resolve("tool")).assert().isEqualTo(first)
    }

    @Test
    fun `a changed map, model, sample, time zone or tool gives another fingerprint`() {
        files(directory)
        val first = fingerprint()
        fingerprint(sample = 10).assert().isNotEqualTo(first)
        fingerprint(zone = ZoneId.of("Asia/Shanghai")).assert().isNotEqualTo(first)
        fingerprint(tool = null).assert().isNotEqualTo(first)
        // #9850: a result recorded against one pair of stores never stands for another.
        fingerprint(
            stores = StoreIdentities(mapOf("order_event_stream" to "another source"), "target")
        ).assert().isNotEqualTo(first)
        fingerprint(
            stores = StoreIdentities(mapOf("order_event_stream" to "source"), "another target")
        ).assert().isNotEqualTo(first)
        write(directory.resolve("lib/classes/State.class"), "state, changed")
        val model = fingerprint()
        model.assert().isNotEqualTo(first)
        write(directory.resolve("migration-map.json"), "{ }")
        fingerprint().assert().isNotEqualTo(model)
        Files.delete(directory.resolve("manifest.json"))
        fingerprint().assert().isNotEqualTo(model)
    }

    @Test
    fun `the tool's own code counts by default, its whole distribution when it runs from a jar`() {
        files(directory)
        ComparisonFingerprint.of(config(), 100, StoreIdentities(mapOf("order_event_stream" to "source"), "target"))
            .assert().isNotEqualTo(fingerprint(tool = null))
        val jar = directory.resolve("tool/migrate-data.jar")
        ComparisonFingerprint.toolOf(jar).assert().isEqualTo(jar.parent)
        val classes = directory.resolve("lib/classes")
        ComparisonFingerprint.toolOf(classes).assert().isEqualTo(classes)
    }

    @Test
    fun `snapshot fingerprint ignores map edits and tracks manifests, classpath, time zone, and tool (#11482)`() {
        files(directory)
        val tool = directory.resolve("tool")
        val first = ComparisonFingerprint.forSnapshots(config(), ZoneId.of("UTC"), tool)
        first.assert().hasSize(64)

        // Adding state.ignore to migration-map.json does not alter snapshot content or invalidate its fingerprint.
        write(directory.resolve("migration-map.json"), """{"state":{"ignore":["$.transient"]}}""")
        ComparisonFingerprint.forSnapshots(config(), ZoneId.of("UTC"), tool).assert().isEqualTo(first)

        // Changes to time zone, tool, classpath, or manifest do change the snapshot fingerprint.
        ComparisonFingerprint.forSnapshots(config(), ZoneId.of("Asia/Shanghai"), tool).assert().isNotEqualTo(first)
        ComparisonFingerprint.forSnapshots(config(), ZoneId.of("UTC"), null).assert().isNotEqualTo(first)
        write(directory.resolve("lib/classes/State.class"), "state, changed")
        val afterModel = ComparisonFingerprint.forSnapshots(config(), ZoneId.of("UTC"), tool)
        afterModel.assert().isNotEqualTo(first)
        write(directory.resolve("manifest.json"), """{"changed":true}""")
        ComparisonFingerprint.forSnapshots(config(), ZoneId.of("UTC"), tool).assert().isNotEqualTo(afterModel)
    }
}
