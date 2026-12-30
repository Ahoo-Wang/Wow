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
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.workers.WorkQueue
import org.gradle.workers.WorkerExecutor
import javax.inject.Inject

/**
 * The Manifest gate, part of `check`: compares the service's merged Manifest with its committed [baseline] and fails
 * when there is no baseline (writing the initial file first in non-CI builds when [autoInitializeBaseline] is `true`,
 * and still failing so the file is reviewed and committed before a build passes; naming `updateWowManifestBaseline`
 * when it does not write), when the baseline was recorded by another schema generator revision (reporting that mismatch
 * instead of a list of breaks), when a change breaks the contract (listing each breaking change with its path,
 * `contexts[shop].aggregates[cart].commands[AddItem]`), and when the baseline is not the Manifest this build produces,
 * its version aside: the baseline records every change, so its diff in review shows what the clients will see. Every
 * change, additive or breaking, goes to [report]. The commands the service's sagas send are compared by their names,
 * with the aliases the peer contracts on the merge's [classpath] keep. It runs in an isolated worker with the tools,
 * like [MergeManifest].
 */
@CacheableTask
internal abstract class CheckManifestCompatibility @Inject constructor(
    private val workers: WorkerExecutor
) : DefaultTask() {
    /** The committed baseline, [WowServiceExtension.manifestBaseline]; a missing one fails the gate. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val baseline: RegularFileProperty

    /** The service's merged Manifest, what [MergeManifest] writes. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifest: RegularFileProperty

    /**
     * The class path the Manifest was merged from ([MergeManifest.classpath]): its peer contracts name the commands
     * the service's sagas send, so a peer's command renamed with its old name kept as an alias is no change.
     */
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** The tools that compare the Manifests: the `wowTools` configuration. */
    @get:Classpath
    abstract val tools: ConfigurableFileCollection

    /** The service module, as a failure names it: `project ':shop-server'`. */
    @get:Input
    abstract val owner: Property<String>

    /**
     * Whether to write the initial [baseline] automatically when the file does not exist yet (enabled only in non-CI
     * builds when [WowServiceExtension.autoInitializeBaseline] is `true`); the build that writes the file still fails
     * so the baseline is reviewed and committed before a build passes.
     *
     * No input: it is read only while there is no baseline, when the gate is neither up to date nor cached (its
     * `outputs`, in [ServiceRole]). As an input, the `CI` variable behind it would split the build cache between local
     * builds and CI.
     */
    @get:Internal
    abstract val autoInitializeBaseline: Property<Boolean>

    /** The classified changes, the breaking ones first. */
    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        submit(workers.classLoaderIsolation { spec -> spec.classpath.from(tools) })
    }

    internal fun submit(queue: WorkQueue) {
        val baselineFile = baseline.get().asFile
        if (autoInitializeBaseline.getOrElse(false) && !baselineFile.exists()) {
            ManifestToolsWork.submit(
                queue,
                "recordBaseline",
                manifest,
                baselineFile,
                false,
                report,
                owner,
                classpath,
                false,
                warn = true,
            )
            // The baseline is on disk before the build fails for it.
            queue.await()
            error(
                "${owner.get()} had no Manifest baseline: wrote the initial baseline to " +
                    "${baselineFile.absolutePath}. Review it, commit it, and run the build again.",
            )
        }
        ManifestToolsWork.submit(queue, "checkCompatibility", baselineFile, manifest, report, owner, classpath)
    }
}
