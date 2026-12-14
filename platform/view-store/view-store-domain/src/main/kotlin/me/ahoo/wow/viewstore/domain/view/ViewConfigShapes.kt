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

import me.ahoo.wow.viewstore.api.ViewKind
import tools.jackson.databind.JsonNode

/**
 * Write-side skeleton checks for each [ViewKind] (#9142), matching the view engine's per-kind `validateShape`,
 * filter-tree shape, dashboard `timeGrouping`, and owned-analysis shapes. Semantic validation (field names,
 * operators, chart families, layouts) remains the engine's.
 */
internal object ViewConfigShapes {
    private const val DASHBOARD_GRID_COLUMNS = 24
    private val FILTER_GROUP_OPS = setOf("and", "or", "nor")

    fun problemOf(kind: ViewKind, config: JsonNode): String? = when (kind) {
        ViewKind.RECORD -> recordProblem(config)
        ViewKind.ANALYSIS -> analysisProblem(config)
        ViewKind.DASHBOARD -> dashboardProblem(config)
        ViewKind.UNKNOWN -> "A view's config kind must be one of ${ViewConfigs.KNOWN_KINDS}."
    }

    private fun recordProblem(config: JsonNode): String? =
        filterProblem(config.get("filter"), "filter")
            ?: listProblem(config.get("sort"), "sort") { it.hasString("field") }
            ?: tableProblem(config.get("table"), "table", "field")
            ?: recordCardProblem(config.get("card"))
            ?: optionalListProblem(config, "summaries") { it.hasString("field") && it.hasString("function") }
            ?: optionalProblem(config, "kanban", ::kanbanProblem)

    private fun recordCardProblem(card: JsonNode?): String? {
        if (card == null || !card.isObject) {
            return "A view's config card must be an object."
        }
        if (!card.hasString("title")) {
            return "A view's config card.title must be a string."
        }
        return listProblem(card.get("fields"), "card.fields") { it.isString }
    }

    private fun kanbanProblem(kanban: JsonNode): String? {
        if (!kanban.hasString("lane")) {
            return "A view's config kanban must be an object with a string lane."
        }
        return optionalListProblem(kanban, "hidden", "kanban.hidden") { it.isString || it.isNumber }
    }

    private fun analysisProblem(config: JsonNode, prefix: String = ""): String? =
        filterProblem(config.get("filter"), "${prefix}filter")
            ?: listProblem(config.get("groups"), "${prefix}groups") { it.hasString("alias") }
            ?: filteredListProblem(config.get("metrics"), "${prefix}metrics", "alias")
            ?: listProblem(config.get("sort"), "${prefix}sort") { it.hasString("alias") }
            ?: optionalProblem(config, "elements") { filteredListProblem(it, "${prefix}elements", "path") }
            ?: tableProblem(config.get("table"), "${prefix}table", "alias")
            ?: objectProblem(config.get("chart"), "${prefix}chart")
            ?: optionalProblem(config, "top") { objectProblem(it, "${prefix}top") }

    private fun dashboardProblem(config: JsonNode): String? {
        val columns = config.get("columns")
        if (columns == null || !columns.isIntegralNumber || columns.intValue() != DASHBOARD_GRID_COLUMNS) {
            return "A view's config columns must be $DASHBOARD_GRID_COLUMNS."
        }
        if (!config.hasArray("tabs")) {
            return "A view's config tabs must be an array."
        }
        return filterProblem(config.get("fixed"), "fixed")
            ?: listProblem(config.get("fields"), "fields") { it.hasString("name") }
            ?: optionalProblem(config, "timeGrouping", ::timeGroupingProblem)
            ?: dashboardPanelsProblem(config.get(ViewConfigs.PANELS))
    }

    private fun timeGroupingProblem(grouping: JsonNode): String? =
        if (!grouping.isObject || !grouping.hasArray("units")) {
            "A view's config timeGrouping must be an object with a units array."
        } else {
            null
        }

    private fun dashboardPanelsProblem(panels: JsonNode?): String? {
        if (panels == null || !panels.isArray) {
            return "A view's config ${ViewConfigs.PANELS} must be an array."
        }
        return panels.firstNotNullOfOrNull { panel ->
            optionalProblem(panel, "owned", ::ownedPanelProblem)
        }
    }

    private fun ownedPanelProblem(owned: JsonNode): String? {
        if (!owned.hasString("definitionId")) {
            return "A panel's owned view must be an object with a string definitionId and analysis config."
        }
        val config = owned.get("config")
        if (config == null || !config.isObject || config.stringOrNull(ViewConfigs.KIND) != ViewKind.ANALYSIS.value) {
            return "A panel's owned.config must be an analysis config object."
        }
        return analysisProblem(config, "panels.owned.config.")
    }

    private fun tableProblem(table: JsonNode?, path: String, entryKey: String): String? =
        objectProblem(table, path) ?: listProblem(table!!.get("columns"), "$path.columns") { it.hasString(entryKey) }

    private fun filteredListProblem(list: JsonNode?, path: String, key: String): String? {
        if (list == null || !list.isArray) {
            return "A view's config $path must be an array."
        }
        return list.firstNotNullOfOrNull { entry ->
            if (!entry.hasString(key)) {
                "Each entry of a view's config $path must be an object with a string $key."
            } else {
                optionalProblem(entry, "filter") { filterProblem(it, "$path.filter") }
            }
        }
    }

    private fun filterProblem(node: JsonNode?, path: String): String? {
        if (node == null || !isFilterGroup(node)) {
            return "A view's config $path must be a filter group with op and children."
        }
        val stack = ArrayDeque<JsonNode>()
        stack.addLast(node)
        while (stack.isNotEmpty()) {
            val children = stack.removeLast().get("children")
            for (child in children) {
                if (isFilterGroup(child)) {
                    stack.addLast(child)
                } else if (!isFilterLeaf(child)) {
                    return "Each node of a view's config $path must be a filter group or condition."
                }
            }
        }
        return null
    }

    private fun isFilterGroup(node: JsonNode): Boolean =
        node.isObject && node.stringOrNull("op") in FILTER_GROUP_OPS && node.hasArray("children")

    private fun isFilterLeaf(node: JsonNode): Boolean =
        node.isObject && !node.hasArray("children") && node.hasString("field") && node.hasString("operator")

    private fun objectProblem(node: JsonNode?, path: String): String? =
        if (node == null || !node.isObject) "A view's config $path must be an object." else null

    private fun listProblem(list: JsonNode?, path: String, validEntry: (JsonNode) -> Boolean): String? {
        if (list == null || !list.isArray) {
            return "A view's config $path must be an array."
        }
        return if (list.all(validEntry)) null else "Each entry of a view's config $path has an invalid shape."
    }

    private fun optionalProblem(parent: JsonNode, key: String, check: (JsonNode) -> String?): String? =
        parent.get(key)?.let(check)

    private fun optionalListProblem(
        parent: JsonNode,
        key: String,
        path: String = key,
        validEntry: (JsonNode) -> Boolean,
    ): String? = parent.get(key)?.let { listProblem(it, path, validEntry) }

    private fun JsonNode.stringOrNull(key: String): String? = get(key)?.takeIf { it.isString }?.stringValue()

    private fun JsonNode.hasString(key: String): Boolean = isObject && get(key)?.isString == true

    private fun JsonNode.hasArray(key: String): Boolean = get(key)?.isArray == true
}
