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

package me.ahoo.wow.compiler.model.manifest

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import tools.jackson.databind.json.JsonMapper

/** The resources a module's model writes for the service's Manifest: its fragment, and its events' upgrade floors. */
internal object ManifestFragmentFiles {
    // A plain tree needs no Kotlin module, whose reflection KSP's class loader does not provide.
    private val WRITER = JsonMapper.builder().build().writerWithDefaultPrettyPrinter()

    /**
     * The path below [Manifest.FRAGMENT_DIRECTORY] / [Manifest.EVENT_UPGRADES_DIRECTORY] for a module of [context] and
     * optional project [module] name (`wow.manifest.module`): `<context>/<module>` when [module] is set, else
     * `<context>`. Because a context name holds no `/` or `.`, different contexts never collide even when polyrepo
     * builds share a project path such as `:domain` (#11355).
     */
    fun nameOf(context: String, module: String?): String = if (module == null) context else "$context/$module"

    /**
     * Writes [fragment] as `META-INF/wow/manifest/<name>.json` ([Manifest.FRAGMENT_DIRECTORY]) and, when [floors]
     * has an event, `META-INF/wow/event-upgrades/<name>.json` ([Manifest.EVENT_UPGRADES_DIRECTORY]) beside it, the
     * earliest revision a typed consumer reads of each ([ManifestFragmentBuilder.upgradeFloors]).
     */
    fun write(
        codeGenerator: CodeGenerator,
        dependencies: Dependencies,
        name: String,
        fragment: Manifest,
        floors: Map<String, Int>,
    ) {
        codeGenerator.createNewFileByPath(dependencies, "${Manifest.FRAGMENT_DIRECTORY}/$name", "json")
            .bufferedWriter().use { it.write(WRITER.writeValueAsString(ManifestTree.write(fragment))) }
        if (floors.isEmpty()) return
        codeGenerator.createNewFileByPath(dependencies, "${Manifest.EVENT_UPGRADES_DIRECTORY}/$name", "json")
            .bufferedWriter().use { it.write(WRITER.writeValueAsString(floors.toSortedMap())) }
    }
}
