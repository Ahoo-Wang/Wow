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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** A delegating snapshot store that changes `load` changes `loadAll` too ([SnapshotLoadRules]). */
class SnapshotLoadRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `every delegating snapshot store of the main sources that overrides load should override loadAll`() {
        SnapshotLoadRules.missing(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `a delegating store overriding load alone should be caught, one overriding both or a native store not`(
        @TempDir root: File,
    ) {
        val project = WowProject("sample", "sample")
        File(root, "sample/src/main/kotlin/me/ahoo/wow/sample/Stores.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                internal class Gated(private val store: SnapshotStore) : SnapshotStore by store {
                    override suspend fun load(ref: AggregateRef): SnapshotRecord? = store.load(ref)
                }
                internal class Both(private val store: SnapshotStore) : SnapshotStore by store {
                    override suspend fun load(ref: AggregateRef): SnapshotRecord? = store.load(ref)

                    override suspend fun loadAll(refs: Collection<AggregateRef>) = store.loadAll(refs)
                }
                class Native : SnapshotStore {
                    override suspend fun save(snapshot: SnapshotRecord): Boolean = true

                    override suspend fun load(ref: AggregateRef): SnapshotRecord? = null
                }
                class Saves(private val store: SnapshotStore) : SnapshotStore by store {
                    override suspend fun save(snapshot: SnapshotRecord): Boolean = store.save(snapshot)
                }
                """.trimIndent(),
            )
        }
        SnapshotLoadRules.missing(root, listOf(project)).assert()
            .containsExactly("sample/src/main/kotlin/me/ahoo/wow/sample/Stores.kt:2")
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
