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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.viewstore.server.system

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.read.FreshnessListener
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.read.Positioned
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.SystemViewSource
import me.ahoo.wow.viewstore.api.ViewKind
import me.ahoo.wow.viewstore.server.unservedViewQueries
import me.ahoo.wow.viewstore.server.viewQueries
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tools.jackson.databind.node.ObjectNode

/**
 * The configured system views: checked at startup, matched by tenant and application, revised by content; and the stored
 * ones, each served as it is stored and none left out.
 */
class SystemViewsTest {
    private fun entry(
        id: String = "all",
        title: String = "All",
        config: String = RECORD_JSON,
        tenantId: String = "",
        appId: String = "",
        definitionId: String = "orders",
    ) = SystemViewProperties(tenantId, appId, id, definitionId, title, config)

    @Test
    fun `an entry should be for its tenant and application, or every one when blank`() {
        val views = ConfiguredSystemViews(
            listOf(
                entry("all"),
                entry("t1", tenantId = "t1"),
                entry("a1", appId = "a1"),
                entry("both", "B", RECORD_JSON, "t1", "a1")
            ),
        )
        views.systemViews("t1", "a1").map { it.id }.assert().containsExactly("all", "t1", "a1", "both")
        views.systemViews("t2", "a2").map { it.id }.assert().containsExactly("all")
    }

    @Test
    fun `a revision should change exactly when the content does`() {
        val one = SystemViews.of("v", "orders", " All ", RECORD_MAP)
        one.title.assert().isEqualTo("All")
        SystemViews.of("other-id", "orders", "All", RECORD_MAP).revision.assert().isEqualTo(one.revision)
        SystemViews.of("v", "orders", "All", ANALYSIS_MAP).revision.assert().isNotEqualTo(one.revision)
    }

    @Test
    fun `an entry a saved view could not be should stop the service`() {
        listOf(
            entry(id = " "),
            entry(id = "system:all"),
            entry(title = " "),
            entry(definitionId = " "),
            entry(config = """{"kind":"chart"}"""),
            entry(config = "[1]"),
        ).forEach { bad ->
            assertThrownBy<IllegalArgumentException> { ConfiguredSystemViews(listOf(bad)) }
        }
        assertThrownBy<IllegalArgumentException> { ConfiguredSystemViews(listOf(entry(), entry(title = "Again"))) }
        ConfiguredSystemViews(listOf(entry(), entry(appId = "a1"))).systemViews("t", "a1").assert().hasSize(2)
    }

    private fun row(id: String, config: String = RECORD_JSON, kind: String = "record", version: Int = 1): ObjectNode =
        WowJson.mapper.createObjectNode().apply {
            put("aggregateId", id)
            put("version", version)
            putObject("state").apply {
                put("definitionId", "orders")
                put("title", "Title of $id")
                put("kind", kind)
                set("config", WowJson.mapper.readTree(config))
            }
        }

    /**
     * The system views over the stored [rows], read as a store reads them (a list and a stream stop at their limit), the
     * snapshots being [freshness].
     */
    private fun systemViews(
        rows: List<ObjectNode>,
        configured: List<SystemViewProperties> = emptyList(),
        freshness: ReadFreshness = ReadFreshness.CURRENT,
    ) = StoredSystemViews(ConfiguredSystemViews(configured)) {
        val queries = mockk<RowQueries<ObjectNode>> {
            every { list(any()) } answers { rows.matching(firstArg()).take(firstArg<ListQuery>().limit!!).asFlow() }
            every { stream(any(), any()) } answers {
                val limit = firstArg<ListQuery>().limit ?: rows.size
                rows.matching(firstArg()).take(limit).map { Positioned.of(it, null) }.asFlow()
            }
        }
        viewQueries(queries, freshness)
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `a view not found by its id should fail while the snapshots may miss it, and a list should answer none`(
        freshness: ReadFreshness,
    ): Unit = runBlocking {
        val none = systemViews(emptyList(), freshness = freshness)
        assertThrows<StorageUnavailableException> { none.systemView("t1", "app", "all") }
        none.systemViews("t1", "app").assert().isEmpty()
        none.systemViews("t1", "app", "orders").assert().isEmpty()

        val configured = systemViews(emptyList(), listOf(entry("all")), freshness)
        configured.systemView("t1", "app", "all")!!.source.assert().isEqualTo(SystemViewSource.CONFIGURED)
        configured.systemViews("t1", "app").map { it.id }.assert().containsExactly("all")
        configured.systemViews("t1", "app", "orders").map { it.id }.assert().containsExactly("all")
        // The configured one answers for itself alone.
        assertThrows<StorageUnavailableException> { configured.systemView("t1", "app", "other") }
        configured.systemViews("t1", "app", "customers").assert().isEmpty()

        // One that is found is answered, and wins over the configured one of its id.
        val stored = systemViews(listOf(row("all"), row("kept")), listOf(entry("all")), freshness)
        stored.systemView("t1", "app", "all")!!.source.assert().isEqualTo(SystemViewSource.STORED)
        stored.systemView("t1", "app", "kept")!!.source.assert().isEqualTo(SystemViewSource.STORED)
        stored.systemViews("t1", "app").map { it.source }.toSet().assert().containsExactly(SystemViewSource.STORED)
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["CURRENT", "UNKNOWN"])
    fun `no stored view found should read as none where the snapshots are not known to miss one`(
        freshness: ReadFreshness,
    ): Unit = runBlocking {
        val none = systemViews(emptyList(), freshness = freshness)
        none.systemView("t1", "app", "all").assert().isNull()
        none.systemViews("t1", "app").assert().isEmpty()
        val configured = systemViews(emptyList(), listOf(entry("all")), freshness)
        configured.systemView("t1", "app", "other").assert().isNull()
        configured.systemViews("t1", "app").map { it.id }.assert().containsExactly("all")
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class)
    fun `an answered read should tell how fresh the snapshots are, a configured view's as a stored one's`(
        freshness: ReadFreshness,
    ): Unit = runBlocking {
        val told = mutableListOf<ReadFreshness>()
        val listener = FreshnessListener { told += it }
        // The configured view answers for itself, and the snapshots may miss one stored over it all the same.
        val configured = systemViews(emptyList(), listOf(entry("all")), freshness)
        configured.systemView("t1", "app", "all", listener)!!.source.assert().isEqualTo(SystemViewSource.CONFIGURED)
        told.assert().containsExactly(freshness)
        configured.systemViews("t1", "app", freshness = listener).map { it.id }.assert().containsExactly("all")
        told.assert().containsExactly(freshness, freshness)

        val stored = systemViews(listOf(row("kept")), freshness = freshness)
        stored.systemView("t1", "app", "kept", listener)!!.source.assert().isEqualTo(SystemViewSource.STORED)
        stored.systemViews("t1", "app", "orders", listener).map { it.id }.assert().containsExactly("kept")
        // A list that finds none is an answer too.
        systemViews(emptyList(), freshness = freshness).systemViews("t1", "app", null, listener).assert().isEmpty()
        told.assert().hasSize(5).containsOnly(freshness)
    }

    @ParameterizedTest
    @EnumSource(ReadFreshness::class, names = ["REBUILDING", "BEHIND"])
    fun `a refused read should tell no freshness`(freshness: ReadFreshness): Unit = runBlocking {
        val told = mutableListOf<ReadFreshness>()
        val configured = systemViews(emptyList(), listOf(entry("all")), freshness)
        assertThrows<StorageUnavailableException> {
            configured.systemView("t1", "app", "other", FreshnessListener { told += it })
        }
        told.assert().isEmpty()
    }

    @Test
    fun `stored views that cannot be read should not read as none`(): Unit = runBlocking {
        val configured = ConfiguredSystemViews(listOf(entry()))
        listOf<NodeQueryApi?>(null, unservedViewQueries()).forEach { api ->
            val views = StoredSystemViews(configured) { api }
            assertThrownBy<StorageUnavailableException> { runBlocking { views.systemViews("t1", "app") } }
            assertThrownBy<StorageUnavailableException> { runBlocking { views.systemView("t1", "app", "all") } }
        }
    }

    /** The rows of the id [query] names, or every one when it names none. */
    private fun List<ObjectNode>.matching(query: ListQuery): List<ObjectNode> {
        val id = (query.filter as AndFilter).operands.filterIsInstance<IdFilter>().singleOrNull()?.value
        return filter { id == null || it["aggregateId"].asString() == id }
    }

    @Test
    fun `a stored view should be listed and read by its id as it is stored, though a write would refuse it`(): Unit =
        runBlocking {
            val board = """{"kind":"dashboard","panels":[]}"""
            val future = """{"kind":"kanban","lanes":[]}"""
            // The checks of a write refuse each of them: a board without its 24 columns, a kind this version does not
            // know, an id kept for the views declared in code.
            assertThrownBy<IllegalArgumentException> { ConfiguredSystemViews(listOf(entry(config = board))) }
            val views = systemViews(
                listOf(
                    row("kept"),
                    row("board", board, kind = "dashboard", version = 3),
                    row("future", future, kind = "kanban"),
                    row("system:imported"),
                ),
                configured = listOf(entry("board", title = "Configured"), entry("all")),
            )
            val listed = views.systemViews("t1", "app")
            listed.map { it.id to it.kind }.assert().containsExactly(
                "all" to ViewKind.RECORD,
                "kept" to ViewKind.RECORD,
                "board" to ViewKind.DASHBOARD,
                "future" to ViewKind.UNKNOWN,
                "system:imported" to ViewKind.RECORD,
            )
            listed.single { it.id == "board" }.let { view ->
                view.title.assert().isEqualTo("Title of board")
                view.config.assert().isEqualTo(mapOf("kind" to "dashboard", "panels" to emptyList<Any>()))
                view.source.assert().isEqualTo(SystemViewSource.STORED)
                view.version.assert().isEqualTo(3)
            }
            listed.single { it.id == "future" }.config["kind"].assert().isEqualTo("kanban")
            // The revision is the hash of the content, a stored view's as a configured one's.
            listed.single { it.id == "kept" }.revision.assert()
                .isEqualTo(SystemViews.of("other-id", "orders", "Title of kept", RECORD_MAP).revision)
            listed.forEach { view ->
                views.systemView("t1", "app", view.id).assert().describedAs(view.id).isEqualTo(view)
            }
        }

    @Test
    fun `every stored view should be listed, however many there are`(): Unit = runBlocking {
        val ids = (1..1001).map { "view-$it" }
        val views = systemViews(ids.map { row(it) })
        views.systemViews("t1", "app").map { it.id }.assert().isEqualTo(ids)
        views.systemViews("t1", "app", "orders").map { it.id }.assert().isEqualTo(ids)
    }

    private companion object {
        const val RECORD_JSON =
            """{"kind":"record","filter":{"op":"and","children":[]},"sort":[],"table":{"columns":[{"field":"id"}]},"card":{"title":"id","fields":[]}}"""
        val RECORD_MAP: Map<String, Any?> = mapOf(
            "kind" to "record",
            "filter" to mapOf("op" to "and", "children" to emptyList<Any>()),
            "sort" to emptyList<Any>(),
            "table" to mapOf("columns" to listOf(mapOf("field" to "id"))),
            "card" to mapOf("title" to "id", "fields" to emptyList<Any>()),
        )
        val ANALYSIS_MAP: Map<String, Any?> = mapOf(
            "kind" to "analysis",
            "filter" to mapOf("op" to "and", "children" to emptyList<Any>()),
            "groups" to emptyList<Any>(),
            "metrics" to emptyList<Any>(),
            "sort" to emptyList<Any>(),
            "table" to mapOf("columns" to emptyList<Any>()),
            "chart" to emptyMap<String, Any?>(),
        )
    }
}
