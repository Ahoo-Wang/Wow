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

package me.ahoo.wow.query.policy

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.policy.AccessFixtures.DOCUMENT
import me.ahoo.wow.query.policy.AccessFixtures.MANIFEST
import me.ahoo.wow.query.policy.AccessFixtures.NOTE
import me.ahoo.wow.query.policy.AccessFixtures.caller
import me.ahoo.wow.query.policy.AccessFixtures.documents
import me.ahoo.wow.query.policy.AccessFixtures.record
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * A state read of an aggregate whose snapshots are off (`@AggregateRoot(snapshot = false)`) in a service with a policy
 * (#7536): it is read through a policy gateway, whose schema is the snapshot model's of the Manifest. That schema
 * declared nothing for such an aggregate, so the gateway masked by an empty schema, answering its `@Sensitive` values
 * raw, and admitted by attributes it did not declare, hiding a governed aggregate from every caller.
 */
class SnapshotsOffStateReadTest {
    /** [MANIFEST] with the documents' and notes' snapshots off and a confidential `secret` in every state. */
    private val manifest: Manifest = MANIFEST.copyWith(
        contexts = MANIFEST.contexts.map { context ->
            context.copyWith(
                aggregates = context.aggregates.map { aggregate ->
                    if (aggregate.name != DOCUMENT.name && aggregate.name != NOTE.name) return@map aggregate
                    aggregate.copyWith(
                        snapshot = SnapshotManifest(enabled = false),
                        queries = listOf(QueryManifest(QueryRoutes.EVENTS)),
                    )
                },
            )
        },
        defs = MANIFEST.defs.mapValues {
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "title" to mapOf("type" to "string"),
                    "secret" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential")),
                ),
            )
        },
    )

    /** The node: no snapshot query backend, and an access policy for the documents alone. */
    private val engine = QueryEngine.Builder(manifest)
        .accessPolicies(listOf(documents), AccessFixtures::aggregatesOf)
        .build()

    private val alice = caller("alice", "departments" to listOf("sales"))

    /** The state of [record] as a read loads it, holding a secret beside its title. */
    private fun withSecret(record: SnapshotRecord): Snapshot<JsonNode> = Snapshot.of(
        ref = record.ref,
        version = record.version,
        scope = record.scope,
        deleted = record.deleted,
        access = record.access,
        operator = null,
        firstEventTime = record.firstEventTime,
        lastEventTime = record.lastEventTime,
        state = WowJson.mapper.readTree("""{"title":"${record.ref.id}","secret":"s3cr3t"}"""),
    )

    @Test
    fun `an ungoverned aggregate with snapshots off should be read masked though the service has a policy`(): Unit =
        runBlocking {
            val note = withSecret(record(NOTE, "n-alice", owner = "alice"))
            val read = checkNotNull(engine.reads.admitted(alice, note))
            read["secret"].stringValue().assert().isEqualTo("******")
            read["title"].stringValue().assert().isEqualTo("n-alice")
            engine.reads.history(alice, note)["secret"].stringValue().assert().isEqualTo("******")
        }

    @Test
    fun `a governed aggregate with snapshots off should be read by the caller its policy grants, masked`(): Unit =
        runBlocking {
            val hr = withSecret(record(DOCUMENT, "d-hr", mapOf("department" to "hr")))
            engine.reads.admitted(alice, hr).assert().isNull()
            val read = checkNotNull(engine.reads.admitted(caller("dave", "departments" to listOf("hr")), hr))
            read["secret"].stringValue().assert().isEqualTo("******")
        }
}
