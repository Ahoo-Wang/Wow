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
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import java.io.File

/** A Kotlin state of unsigned numbers and a `Number`. */
@Suppress("unused")
class UnsignedAccount(
    val id: String,
    val level: UShort,
    val balance: UInt,
    val total: ULong,
    val rate: Number,
)

/**
 * A baseline recorded before #7706 and #7679, against the schemas this release writes of the same classes, whose wire
 * is unchanged: the gate reports each schema that now says what Wow's JSON reads and writes. The baseline is the
 * Manifest the generator wrote at `0dddba1dae` of [manifest] (`earlier-release.manifest.json`).
 */
class EarlierBaselineTest {
    companion object {
        private const val ACCOUNT = "contexts[bank].aggregates[account]"

        fun manifest(): Manifest = SchemaIntrospector(EarlierBaselineTest::class.java.classLoader).complete(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "bank",
                        aggregates = listOf(
                            AggregateManifest(
                                "account",
                                state = StateManifest(Manifest.schemaRef(UnsignedAccount::class.java.name)),
                                commands = listOf(
                                    CommandManifest(
                                        "OpenAccount",
                                        schema = Manifest.schemaRef(JavaOpenAccount::class.java.name),
                                    ),
                                ),
                                events = listOf(
                                    EventManifest(
                                        "AccountOpened",
                                        schema = Manifest.schemaRef(JavaAccountOpened::class.java.name),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    private fun earlier(): Manifest =
        ManifestJson.read(File(javaClass.getResource("/upgrade/earlier-release.manifest.json")!!.toURI()))

    @Test
    fun `the gate reports what each schema now says, the wire unchanged`() {
        val state = "$ACCOUNT.state"
        val command = "$ACCOUNT.commands[OpenAccount].schema"
        val event = "$ACCOUNT.events[AccountOpened].schema"
        val stateRead = "the state read's clients read the state, which a new state revision does not change"
        ManifestCompatibility.compare(earlier(), manifest()).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                // Each unsigned number, its range now its own; a Number, now a decimal.
                "BREAKING $state.level: range changed from int32 (a Short) to int32 (a UShort): " +
                    "a UShort cannot hold every Short: $stateRead",
                "ADDITIVE $state.level: maximum 65535 imposed",
                "ADDITIVE $state.level: minimum 0 imposed",
                "BREAKING $state.balance: range changed from int32 (an Int) to int64 (a UInt): " +
                    "a UInt cannot hold every Int: $stateRead",
                "ADDITIVE $state.balance: maximum 4294967295 imposed",
                "ADDITIVE $state.balance: minimum 0 imposed",
                "BREAKING $state.total: range changed from int64 (a Long) to bigint (a ULong): " +
                    "a ULong cannot hold every Long: $stateRead",
                "ADDITIVE $state.total: maximum 18446744073709551615 imposed",
                "ADDITIVE $state.total: minimum 0 imposed",
                "BREAKING $state.rate: range changed from no format (a Double) to decimal (a Number): " +
                    "Wow's JSON writes a Double's NaN and infinities as strings, which no BigDecimal reads: $stateRead",
                // A Java reference, now nullable: more an input takes, more an output's readers meet.
                "ADDITIVE $command.owner: type widened from [string] to [null, string]",
                "BREAKING $event.owner: type widened from [string] to [null, string]: the state trace's clients read it",
                // A primitive a record's creator takes, now required: an input's, and what the event's stored
                // records must hold, which the schema cannot tell the earlier ones did (#8431). Every record holds it,
                // so this asks a revision of an upgrade from this pre-release's baseline; its stores are not carried
                // over, and its service records it with -Pwow.manifest.discardHistory.
                "BREAKING $command.count: field made required",
                "UNREADABLE $event.opening: field made required: its records stored at revision 1 no longer read " +
                    "as written. Raise the event's @Revision, with its @Upgrade from revision 1",
            )
    }
}
