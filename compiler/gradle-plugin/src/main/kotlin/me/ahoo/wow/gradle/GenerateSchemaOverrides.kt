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

package me.ahoo.wow.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.workers.WorkQueue
import org.gradle.workers.WorkerExecutor
import javax.inject.Inject

/**
 * Validates an api module's declared [schemaOverrides] and writes them deterministically (sorted keys, UTF-8) to
 * `META-INF/wow/schema-overrides.json` ([ApiRole.SCHEMA_OVERRIDES_RESOURCE]) under [outputDirectory], which the api
 * module's resources and jar include so downstream domain and service modules discover them automatically from the
 * classpath. Runs in an isolated worker with [tools] when [schemaOverrides] is non-empty; clears [outputDirectory]
 * without starting a worker when empty.
 */
@CacheableTask
internal abstract class GenerateSchemaOverrides @Inject constructor(
    private val workers: WorkerExecutor,
) : DefaultTask() {
    /** [WowApiExtension.schemaOverrides]. */
    @get:Input
    abstract val schemaOverrides: MapProperty<String, String>

    /** The validation and serialization tools (`wowTools`), populated only when [schemaOverrides] is non-empty. */
    @get:Classpath
    abstract val tools: ConfigurableFileCollection

    /** The resource directory where `META-INF/wow/schema-overrides.json` is written when [schemaOverrides] is non-empty. */
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val declared = schemaOverrides.get()
        if (declared.isEmpty()) {
            clearOutput()
            return
        }
        submit(workers.classLoaderIsolation { spec -> spec.classpath.from(tools) })
    }

    internal fun submit(queue: WorkQueue) {
        val declared = schemaOverrides.get()
        if (declared.isEmpty()) {
            clearOutput()
            return
        }
        queue.submit(ManifestToolsWork.WriteSchemaOverrides::class.java) { parameters ->
            parameters.schemaOverrides.set(declared)
            parameters.output.set(outputDirectory)
        }
    }

    private fun clearOutput() {
        val output = outputDirectory.get().asFile
        output.deleteRecursively()
        output.mkdirs()
    }
}
