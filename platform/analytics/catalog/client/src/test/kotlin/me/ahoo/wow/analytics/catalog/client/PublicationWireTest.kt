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

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** The feed as it is read from the wire, and a saved copy of it as an earlier node wrote one. */
class PublicationWireTest {
    @Test
    fun `a feed is read from the wire and every member of a publication reaches the dataset`() {
        val feed = WowJson.mapper.readValue(WIRE_FEED_JSON, PublicationFeed::class.java)
        feed.channel.assert().isEqualTo("canary")
        feed.cursor.assert().isEqualTo(42L)
        feed.incremental.assert().isTrue()
        val publication = feed.datasets.single()
        publication.accessSources.single().alias.assert().isEqualTo("o")
        publication.metrics.single().name.assert().isEqualTo("gmv")
        val dataset = toQueryDataset(publication)
        dataset.name.assert().isEqualTo(DatasetName.of("shop", "metrics"))
        dataset.scope.tenantless.assert().isTrue()
        dataset.scope.owner?.path.assert().isEqualTo("owner_id")
        dataset.scope.space?.path.assert().isEqualTo("space_id")
        dataset.backend.assert().isEqualTo("postgres")
        dataset.storage["deduplicate"].asString().assert().isEqualTo("LAST_EVENT")
        dataset.unavailable.assert().isEqualTo("rebuilding")
        dataset.lineage.assert().isEqualTo(QueryDatasetLineage.DECLARED)

        // The same member with a value may protect the rows, so the dataset is withheld, and what it said is kept.
        val newer = WowJson.mapper.readValue(
            WIRE_FEED_JSON.replace(
                "\"aMemberThisNodeDoesNotKnow\": null",
                "\"aMemberThisNodeDoesNotKnow\": \"of another version\"",
            ),
            PublicationFeed::class.java,
        ).datasets.single()
        (PublicationCodec.decode(newer) as DecodedPublication.Withheld).protection.assert().isTrue()
        newer.assert().isNotEqualTo(publication)
        WowJson.mapper.readValue(WowJson.mapper.writeValueAsString(newer), Publication::class.java)
            .assert().isEqualTo(newer)
    }

    private companion object {
        val WIRE_FEED_JSON = """
            {
              "channel": "canary",
              "cursor": 42,
              "incremental": true,
              "datasets": [{
                "name": "shop.metrics",
                "context": "shop",
                "dataset": "metrics",
                "title": "Sales Metrics",
                "schema": {
                  "fields": {
                    "owner_id": {"kind": "scalar", "types": ["string"], "nullable": false, "title": "Owner", "description": "Owner id"},
                    "space_id": {"kind": "scalar", "types": ["string"]},
                    "tags": {"kind": "LIST", "items": {"kind": "scalar", "types": ["string"]}},
                    "secret": {"kind": "scalar", "types": ["string"], "sensitive": {"level": "CONFIDENTIAL", "keepPrefix": 0, "keepSuffix": 4}},
                    "no_level": {"kind": "scalar", "types": ["string"], "sensitive": null},
                    "created_on": {"kind": "scalar", "types": ["string"], "semantic": {"type": "TEMPORAL_DATE"}},
                    "order_id": {"kind": "scalar", "types": ["string"], "semantic": {"type": "REFERENCE", "contextName": "shop", "aggregateName": "order"}},
                    "bad_ref": {"kind": "scalar", "types": ["string"], "semantic": {"type": "REFERENCE", "contextName": "", "aggregateName": ""}},
                    "other_sem": {"kind": "scalar", "types": ["string"], "semantic": {"type": "UNKNOWN"}}
                  }
                },
                "scope": {"owner": "owner_id", "space": "space_id", "tenantless": true},
                "identity": "order_id",
                "eventTime": "created_on",
                "storage": {"backend": "postgres", "table": "public.metrics", "deduplicate": "LAST_EVENT"},
                "accessSources": [{"alias": "o", "context": "shop", "aggregate": "order", "joinKind": "LEFT", "accessColumnPrefix": "o_", "rawAccessColumn": "raw"}],
                "metrics": [{"name": "gmv", "title": "GMV", "description": "Total", "metric": "SUM", "field": "amount"}],
                "catalogVersion": 3,
                "channel": "canary",
                "status": "PUBLISHED",
                "aMemberThisNodeDoesNotKnow": null,
                "unavailable": "rebuilding",
                "tags": ["finance"],
                "updatedAt": 12345
              }]
            }
        """.trimIndent()
    }

    @Test
    fun `access sources keep their service, role, mode, ownership and declarative rule`() {
        val publication = Publication(
            name = "analytics.orders_with_customer",
            context = "analytics",
            dataset = "orders_with_customer",
            schema = PublicationSchema(mapOf("tenant_id" to PublicationField(types = listOf("string")))),
            scope = PublicationScope(tenant = "tenant_id"),
            storage = PublicationStorage("clickhouse", "wow_datasets.orders_with_customer"),
            accessSources = listOf(
                PublicationAccessSource(
                    alias = "o",
                    context = "ordering",
                    aggregate = "order",
                    role = "PRIMARY",
                    accessMode = "RESTRICT",
                    allowUnmatched = false,
                    accessColumnPrefix = "__access_o_",
                    rawAccessColumn = "__access_o__raw",
                    dependentColumns = listOf("order_id"),
                    ownership = "owner",
                    policyMode = "declarative",
                    policyRule = """{"type":"allow"}""",
                    service = "ordering-service",
                ),
                PublicationAccessSource(
                    alias = "c",
                    context = "crm",
                    aggregate = "customer",
                    joinKind = "LEFT",
                    role = "LEFT",
                    accessMode = "MASK_COLUMNS",
                    accessColumnPrefix = "__access_c_",
                    rawAccessColumn = "__access_c__raw",
                    dependentColumns = listOf("customer_name"),
                    ownership = "tenant",
                    policyMode = "delegated",
                    service = "crm-service",
                ),
            ),
        )
        val sources = toQueryDataset(publication).scope.accessSources
        sources.size.assert().isEqualTo(2)
        sources[0].service.assert().isEqualTo("ordering-service")
        sources[0].role.assert().isEqualTo(DatasetAccessSourceRole.PRIMARY)
        sources[0].accessRule.assert().isNotNull()
        sources[1].service.assert().isEqualTo("crm-service")
        sources[1].role.assert().isEqualTo(DatasetAccessSourceRole.LEFT)
        sources[1].mode.assert().isEqualTo(DatasetJoinAccessMode.MASK_COLUMNS)
        sources[1].accessRule.assert().isNull()
    }

    /**
     * A node upgrades with its copy on disk: the file keeps its name, and the members the copy holds that a publication
     * no longer has (`etag`, `aggregateType`) are passed over.
     */
    @Test
    fun `a saved copy an earlier node wrote loads from the same file`(@TempDir directory: Path) {
        val saved = """
            {
              "schemaVersion": 1,
              "channel": "stable",
              "cursor": 42,
              "savedAt": 1700000000000,
              "datasets": [{
                "name": "shop.orders",
                "context": "shop",
                "dataset": "orders",
                "title": "Orders",
                "description": null,
                "schema": {"fields": {"tenant_id": {"kind": "scalar", "types": ["string"], "nullable": false}}},
                "scope": {"tenant": "tenant_id", "owner": null, "space": null, "tenantless": false},
                "identity": null,
                "eventTime": null,
                "storage": {"backend": "clickhouse", "table": "wow_datasets.orders_v1", "deduplicate": "NONE"},
                "accessSources": [],
                "metrics": [],
                "catalogVersion": 1,
                "channel": "stable",
                "etag": "1-abc",
                "status": "PUBLISHED",
                "unavailable": null,
                "tags": [],
                "updatedAt": 1,
                "aggregateType": {"contextName": "shop", "aggregateName": "orders"}
              }]
            }
        """.trimIndent()
        Files.writeString(directory.resolve("dataset-lkg.json.18b29eb16ed64646"), saved)
        val options = DatasetCatalogOptions(
            endpoint = "http://catalog.internal:8080",
            app = "eshop-web",
            contexts = listOf("ordering"),
            tags = listOf("retail"),
        )

        val store = DatasetCatalogLkgStore(
            DatasetCatalogLkgStore.pathFor(directory.resolve("dataset-lkg.json"), options),
        )

        val snapshot = checkNotNull(store.load())
        snapshot.cursor.assert().isEqualTo(42L)
        val publication = snapshot.datasets.single()
        publication.catalogVersion.assert().isEqualTo(1)
        toQueryDataset(publication).title.assert().isEqualTo("Orders")
    }
}
