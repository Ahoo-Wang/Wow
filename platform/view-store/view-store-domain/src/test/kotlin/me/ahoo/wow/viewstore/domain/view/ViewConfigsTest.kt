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

package me.ahoo.wow.viewstore.domain.view

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.ViewKind
import me.ahoo.wow.viewstore.domain.ViewFixtures
import org.junit.jupiter.api.Test

class ViewConfigsTest {
    private fun problem(config: Map<String, Any?>): String? = ViewConfigs.problemOf(config)

    @Test
    fun `a config should name a kind`() {
        problem(ViewFixtures.recordConfig()).assert().isNull()
        problem(ViewFixtures.analysisConfig()).assert().isNull()
        problem(mapOf("kind" to "chart")).assert().contains("kind").doesNotContain("unknown")
        problem(mapOf("kind" to "unknown")).assert().contains("kind").doesNotContain("unknown")
        problem(mapOf("columns" to emptyList<String>())).assert().contains("kind")
        ViewConfigs.kindOf(mapOf("kind" to "analysis")).assert().isEqualTo(ViewKind.ANALYSIS)
        ViewKind.of("unknown").assert().isNull()
        ViewKind.of(null).assert().isNull()
        ViewConfigShapes.problemOf(ViewKind.UNKNOWN, WowJson.mapper.createObjectNode()).assert().contains("kind")
    }

    @Test
    fun `a config should be no larger than the limit`() {
        val large = ViewFixtures.recordConfig() + ("note" to "x".repeat(ViewConfigs.MAX_CONFIG_BYTES))
        problem(large).assert().contains("bytes")
    }

    @Test
    fun `a dashboard's panels should hold what a store can index`() {
        val board = ViewFixtures.dashboardConfig()
        problem(ViewFixtures.dashboardConfig("v1", "v2")).assert().isNull()
        problem(board + ("panels" to null)).assert().contains("panels")
        problem(board - "panels").assert().contains("panels")
        problem(board + ("panels" to "v1")).assert().contains("array")
        problem(board + ("panels" to List(ViewConfigs.MAX_PANELS + 1) { emptyMap<String, Any>() }))
            .assert().contains("limit")
        problem(board + ("panels" to listOf("v1"))).assert().contains("object")
        problem(board + ("panels" to listOf(mapOf("instanceId" to 1)))).assert().contains("string")
        problem(board + ("panels" to listOf(mapOf("opens" to "x".repeat(257))))).assert()
            .contains("opens")
        problem(board + ("panels" to listOf(mapOf("click" to "v1")))).assert().contains("click")
        problem(board + ("panels" to listOf(mapOf("click" to mapOf("instanceId" to null)))))
            .assert().isNull()
    }

    @Test
    fun `a filter tree should reject malformed groups and leaves`() {
        val base = ViewFixtures.recordConfig()
        val nestedFilter = mapOf(
            "op" to "and",
            "children" to listOf(
                mapOf("field" to "status", "operator" to "eq", "value" to "paid"),
                mapOf(
                    "op" to "or",
                    "children" to listOf(mapOf("field" to "amount", "operator" to "gt", "value" to 10)),
                ),
            ),
        )
        problem(base + ("filter" to nestedFilter)).assert().isNull()
        listOf(
            base - "filter",
            base + ("filter" to null),
            base + ("filter" to "oops"),
            base + ("filter" to emptyMap<String, Any?>()),
            base + ("filter" to mapOf("op" to 1, "children" to emptyList<Any>())),
            base + ("filter" to mapOf("op" to "xor", "children" to emptyList<Any>())),
            base + ("filter" to mapOf("op" to "and", "children" to "oops")),
            base + ("filter" to mapOf("op" to "and", "children" to listOf(null))),
            base + ("filter" to mapOf("op" to "and", "children" to listOf(7))),
            base + ("filter" to mapOf("op" to "and", "children" to listOf(mapOf("op" to "xor", "children" to emptyList<Any>())))),
            base + ("filter" to mapOf("op" to "and", "children" to listOf(mapOf("field" to "status", "operator" to "eq", "children" to emptyList<Any>())))),
            base + ("filter" to mapOf("op" to "and", "children" to listOf(mapOf("field" to "status")))),
            base + ("filter" to mapOf("op" to "and", "children" to listOf(mapOf("operator" to "eq")))),
        ).forEach { bad -> problem(bad).assert().contains("filter") }
    }

    @Test
    fun `a record config should match the record skeleton`() {
        val base = ViewFixtures.recordConfig()
        problem(
            base + mapOf(
                "sort" to listOf(mapOf("field" to "id", "direction" to "asc")),
                "summaries" to listOf(mapOf("field" to "amount", "function" to "sum")),
                "kanban" to mapOf("lane" to "status", "hidden" to listOf("archived", 9)),
            ),
        ).assert().isNull()
        problem(base + ("kanban" to mapOf("lane" to "status"))).assert().isNull()

        // Malformed sort, table, card, summaries, and kanban shapes.
        problem(base - "sort").assert().contains("sort")
        problem(base + ("sort" to "oops")).assert().contains("sort")
        problem(base + ("sort" to listOf(null))).assert().contains("sort")
        problem(base + ("sort" to listOf(mapOf("field" to 1)))).assert().contains("sort")
        problem(base - "table").assert().contains("table")
        problem(base + ("table" to null)).assert().contains("table")
        problem(base + ("table" to mapOf("columns" to "oops"))).assert().contains("table.columns")
        problem(
            base + ("table" to mapOf("columns" to listOf(emptyMap<String, Any>())))
        ).assert().contains("table.columns")
        problem(base - "card").assert().contains("card")
        problem(base + ("card" to "oops")).assert().contains("card")
        problem(base + ("card" to mapOf("title" to 1, "fields" to emptyList<String>()))).assert().contains("card.title")
        problem(base + ("card" to mapOf("title" to "id", "fields" to "oops"))).assert().contains("card.fields")
        problem(base + ("card" to mapOf("title" to "id", "fields" to listOf(1)))).assert().contains("card.fields")
        problem(base + ("summaries" to null)).assert().contains("summaries")
        problem(base + ("summaries" to listOf(mapOf("field" to "amount")))).assert().contains("summaries")
        problem(base + ("summaries" to listOf(mapOf("function" to "sum")))).assert().contains("summaries")
        problem(base + ("kanban" to null)).assert().contains("kanban")
        problem(base + ("kanban" to mapOf("lane" to 1))).assert().contains("kanban")
        problem(base + ("kanban" to mapOf("lane" to "status", "hidden" to "oops"))).assert().contains("kanban.hidden")
        problem(
            base + ("kanban" to mapOf("lane" to "status", "hidden" to listOf(true)))
        ).assert().contains("kanban.hidden")
    }

    @Test
    fun `an analysis config should match the analysis skeleton`() {
        val base = ViewFixtures.analysisConfig()
        problem(
            base + mapOf(
                "metrics" to listOf(mapOf("alias" to "orders", "type" to "count", "filter" to ViewFixtures.emptyFilter())),
                "elements" to listOf(mapOf("path" to "items", "filter" to ViewFixtures.emptyFilter())),
                "top" to mapOf("limit" to 10),
            ),
        ).assert().isNull()
        problem(base + ("elements" to listOf(mapOf("path" to "items")))).assert().isNull()

        problem(base - "filter").assert().contains("filter")
        problem(base - "groups").assert().contains("groups")
        problem(base + ("groups" to listOf(emptyMap<String, Any>()))).assert().contains("groups")
        problem(base - "metrics").assert().contains("metrics")
        problem(base + ("metrics" to "oops")).assert().contains("metrics")
        problem(base + ("metrics" to listOf(mapOf("alias" to 1)))).assert().contains("metrics")
        problem(
            base + ("metrics" to listOf(mapOf("alias" to "m", "filter" to "oops")))
        ).assert().contains("metrics.filter")
        problem(base - "sort").assert().contains("sort")
        problem(base + ("sort" to listOf(mapOf("alias" to null)))).assert().contains("sort")
        problem(base + ("elements" to null)).assert().contains("elements")
        problem(base + ("elements" to listOf(mapOf("path" to 7)))).assert().contains("elements")
        problem(
            base + ("elements" to listOf(mapOf("path" to "items", "filter" to null)))
        ).assert().contains("elements.filter")
        problem(base - "table").assert().contains("table")
        problem(base + ("table" to mapOf("columns" to listOf(mapOf("alias" to 1))))).assert().contains("table.columns")
        problem(base - "chart").assert().contains("chart")
        problem(base + ("chart" to null)).assert().contains("chart")
        problem(base + ("top" to "oops")).assert().contains("top")
        problem(base + ("top" to null)).assert().contains("top")
    }

    @Test
    fun `a dashboard config should match the dashboard skeleton`() {
        val base = ViewFixtures.dashboardConfig()
        val ownedPanel = mapOf(
            "id" to "p1",
            "owned" to mapOf("definitionId" to "orders", "config" to ViewFixtures.analysisConfig()),
        )
        problem(
            base + mapOf(
                "fields" to listOf(mapOf("name" to "status", "kind" to "string")),
                "timeGrouping" to mapOf("units" to listOf("DAY", "WEEK")),
                "panels" to listOf(ownedPanel),
            ),
        ).assert().isNull()

        problem(base - "columns").assert().contains("columns")
        problem(base + ("columns" to 12)).assert().contains("columns")
        problem(base + ("columns" to 24.5)).assert().contains("columns")
        problem(base - "tabs").assert().contains("tabs")
        problem(base + ("tabs" to "oops")).assert().contains("tabs")
        problem(base - "fixed").assert().contains("fixed")
        problem(base + ("fixed" to "oops")).assert().contains("fixed")
        problem(base - "fields").assert().contains("fields")
        problem(base + ("fields" to listOf(emptyMap<String, Any>()))).assert().contains("fields")
        problem(base + ("timeGrouping" to null)).assert().contains("timeGrouping")
        problem(base + ("timeGrouping" to "oops")).assert().contains("timeGrouping")
        problem(base + ("timeGrouping" to mapOf("units" to "oops"))).assert().contains("timeGrouping")
        problem(base + ("panels" to listOf(mapOf("owned" to null)))).assert().contains("owned")
        problem(base + ("panels" to listOf(mapOf("owned" to mapOf("definitionId" to 1))))).assert().contains("owned")
        problem(
            base + ("panels" to listOf(mapOf("owned" to mapOf("definitionId" to "orders"))))
        ).assert().contains("owned.config")
        problem(base + ("panels" to listOf(mapOf("owned" to mapOf("definitionId" to "orders", "config" to null)))))
            .assert().contains("owned.config")
        problem(
            base + (
                "panels" to listOf(
                    mapOf("owned" to mapOf("definitionId" to "orders", "config" to ViewFixtures.recordConfig())),
                )
                ),
        ).assert().contains("owned.config")
        problem(
            base + (
                "panels" to listOf(
                    mapOf("owned" to mapOf("definitionId" to "orders", "config" to (ViewFixtures.analysisConfig() - "chart"))),
                )
                ),
        ).assert().contains("panels.owned.config.chart")
    }

    @Test
    fun `the views a dashboard's panels reference should be found at every reference`() {
        val config = mapOf(
            "kind" to "dashboard",
            "panels" to listOf(
                mapOf("instanceId" to "v1", "opens" to "v2"),
                mapOf("click" to mapOf("instanceId" to "v3")),
                "not a panel",
            ),
        )
        ViewConfigs.referencedViews(config).assert().containsExactlyInAnyOrder("v1", "v2", "v3")
        ViewConfigs.referencedViews(ViewFixtures.recordConfig()).assert().isEmpty()
    }

    @Test
    fun `a title and a definition should be neither blank nor too long`() {
        ViewConfigs.titleProblem(" Orders ").assert().isNull()
        ViewConfigs.titleProblem("  ").assert().contains("blank")
        ViewConfigs.titleProblem("x".repeat(ViewConfigs.MAX_TITLE_LENGTH + 1)).assert().contains("longer")
        ViewConfigs.definitionProblem("orders").assert().isNull()
        ViewConfigs.definitionProblem(" ").assert().contains("blank")
        ViewConfigs.definitionProblem("x".repeat(ViewConfigs.MAX_ID_LENGTH + 1)).assert().contains("longer")
    }
}
