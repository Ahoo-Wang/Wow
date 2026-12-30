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

package me.ahoo.wow.analytics.catalog.domain.source

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.ReviewSourceSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.CARD
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.PHONE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/** A redacted value, which shows not even its length, stays redacted: through merges, reviews and syncs. */
class SourceRedactSpec {
    private val masked = FieldSensitivity("phone", SensitivityLevel.DISPLAY)
    private val kept = masked.copy(keepPrefix = 3, keepSuffix = 4)
    private val contact = masked.copy(strategy = "contact")
    private val redacted = masked.copy(redact = true)
    private val catalog = FakeCatalog().apply {
        put(ORDERS_TABLE)
        put(STATE_TABLE)
    }

    private fun spec(id: String, block: AggregateSpec<SourceState>.() -> Unit) = aggregateSpec(
        sourceModel(
            warehouseCatalog = catalog,
            trustedWriters = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop"))),
            knownAggregates = KnownAggregates { context, aggregate -> context == "crm" && aggregate == "member" },
        ),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `a mask in place of a redact loosens, and a redact in place of any mask does not`() {
        listOf(masked, kept, contact).forEach { mask ->
            SourceSensitivity.loosens(was = redacted, now = mask).assert().describedAs("$mask").isTrue()
            SourceSensitivity.loosens(was = mask, now = redacted).assert().describedAs("$mask").isFalse()
        }
        SourceSensitivity.loosens(redacted, redacted).assert().isFalse()
        // Removing redact loosens even when the level rises; raising the level while keeping redact does not.
        val confidential = masked.copy(level = SensitivityLevel.CONFIDENTIAL)
        SourceSensitivity.loosens(was = redacted, now = confidential).assert().isTrue()
        SourceSensitivity.loosens(was = redacted, now = confidential.copy(redact = true)).assert().isFalse()
        SourceSensitivity.loosens(was = confidential, now = redacted).assert().isTrue()
        SourceSensitivity.loosens(was = redacted, now = null).assert().isTrue()
        SourceSensitivity.loosens(was = masked.copy(level = null), now = redacted).assert().isFalse()
    }

    @Test
    fun `claims of one value merge to a redact when either redacts it, in any order, at the higher level`() {
        val columns = listOf(SourceColumn("phone", "String"))
        val confidential = kept.copy(level = SensitivityLevel.CONFIDENTIAL)
        val both = redacted.copy(level = SensitivityLevel.CONFIDENTIAL)
        SourceSensitivity.claimed(listOf(redacted, confidential), columns).assert().containsExactly(both)
        SourceSensitivity.claimed(listOf(confidential, redacted), columns).assert().containsExactly(both)
        SourceSensitivity.claimed(listOf(contact, redacted), columns).assert().containsExactly(redacted)
        // What is not sensitive says nothing of the mask.
        SourceSensitivity.claimed(listOf(masked.copy(level = null), redacted), columns)
            .assert().containsExactly(redacted)
    }

    @Test
    fun `a raw JSON column is redacted when any value below it is`() {
        val pin = FieldSensitivity("state.pin", SensitivityLevel.DISPLAY, redact = true)
        SourceSensitivity.claimed(listOf(CARD, pin), STATE_TABLE.columns).assert()
            .contains(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL, redact = true))
        SourceSensitivity.claimed(listOf(CARD, PHONE), STATE_TABLE.columns).assert()
            .contains(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL))
    }

    @Test
    fun `adopting a claim should keep what the source redacts, pending an approval, and take what the claim redacts`() {
        val (tightened, none) = SourceSensitivity.adopt(
            current = listOf(contact),
            previous = listOf(contact),
            claimed = listOf(redacted),
            pending = emptyList(),
        )
        tightened.assert().containsExactly(redacted)
        none.assert().isEmpty()

        val (held, pending) = SourceSensitivity.adopt(
            current = listOf(redacted),
            previous = listOf(redacted),
            claimed = listOf(kept),
            pending = emptyList(),
        )
        held.assert().containsExactly(redacted)
        pending.assert().containsExactly("phone")
        SourceSensitivity.approve(held, listOf(kept), setOf("phone")).assert().containsExactly(kept)
    }

    @Test
    fun `an analyst's review should redact a value at a level, and with no other mask`() = spec(ORDERS_ID) {
        givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS))
        listOf(redacted.copy(keepPrefix = 1), redacted.copy(keepSuffix = 1), redacted.copy(strategy = "contact"))
            .forEach { both ->
                whenCommand(ReviewSourceSensitivity(listOf(both))) {
                    expectRejected(SourceRejections.INVALID) {
                        message.assert().isEqualTo("phone is redacted: it keeps no characters and names no strategy.")
                    }
                }
            }
        whenCommand(ReviewSourceSensitivity(listOf(redacted.copy(level = null)))) {
            expectRejected(SourceRejections.INVALID) {
                message.assert().isEqualTo("phone is redacted: name the level it is sensitive at.")
            }
        }
        whenCommand(ReviewSourceSensitivity(listOf(redacted))) {
            expectEvents(SourceSensitivityReviewed(listOf(redacted)))
            expectState { sensitivityOf("phone").assert().isEqualTo(redacted) }
        }
    }

    @Test
    fun `a Wow source's redacted value should not be given a mask by a review`() = spec(STATE_ID) {
        val card = CARD.copy(redact = true)
        catalog.rows += stateRow(sensitive = listOf(PHONE, card))
        givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
        whenCommand(ReviewSourceSensitivity(listOf(CARD))) {
            expectRejected(SourceRejections.LOOSENING) {
                message.assert().contains("${CARD.path} is CONFIDENTIAL (redact)")
            }
        }
        whenCommand(ReviewSourceSensitivity(listOf(PHONE.copy(keepPrefix = 0, keepSuffix = 0, redact = true)))) {
            expectEventTypes(SourceSensitivityReviewed::class)
        }
    }

    @Test
    fun `a source that adopted its row before a redact was read should adopt it again, once`() = spec(STATE_ID) {
        catalog.rows += stateRow(sensitive = listOf(PHONE, CARD))
        givenCommands(SyncSource(FakeCatalog.DATABASE, STATE))
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
        // The same row, of the same fingerprint, as it is read now.
        val card = CARD.copy(redact = true)
        catalog.rows[0] = stateRow(sensitive = listOf(PHONE, card))
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) {
            expectEventTypes(WowEnrichmentAdopted::class)
            expectState {
                sensitivityOf(CARD.path).assert().isEqualTo(card)
                sensitivityOf("state").assert()
                    .isEqualTo(FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL, redact = true))
                sensitivityOf(PHONE.path).assert().isEqualTo(PHONE)
                pending.assert().isEmpty()
            }
        }
        whenCommand(SyncSource(FakeCatalog.DATABASE, STATE)) { expectUnchanged() }
    }
}
