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

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logging
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.function.Consumer

/**
 * The work the plugin hands to its isolated workers. The tools (`wow-manifest-tools`: `me.ahoo.wow.manifest.tools.ManifestTools`,
 * with victools, Jackson and the kernel) are on the worker's class path only, never on the plugin's, so these actions
 * reach them by name, from their own class loader, and pass JDK types only.
 */
internal object ManifestToolsWork {
    const val TOOLS = "me.ahoo.wow.manifest.tools.ManifestTools"

    fun call(loader: ClassLoader, method: String, vararg arguments: Any?): Any? {
        val tools = Class.forName(TOOLS, true, loader)
        val function = tools.methods.single { it.name == method }
        return try {
            function.invoke(null, *arguments)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    /**
     * What the tools tell of a peer contract they read leniently (a value of a newer Wow left out), or of a state's
     * class they could not probe, as a JDK type the worker's class loader shares: each a warning of the build's log,
     * under [action]'s name.
     */
    private fun warnings(action: Class<*>): Consumer<String> {
        val logger = Logging.getLogger(action)
        return Consumer { logger.warn(it) }
    }

    /** Validates and writes an api module's `META-INF/wow/schema-overrides.json` (`ManifestTools.writeSchemaOverrides`). */
    abstract class WriteSchemaOverrides : WorkAction<WriteSchemaOverrides.Parameters> {
        interface Parameters : WorkParameters {
            val schemaOverrides: MapProperty<String, String>
            val output: DirectoryProperty
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "writeSchemaOverrides",
                parameters.schemaOverrides.get(),
                parameters.output.get().asFile,
            )
        }
    }

    /** Completes one fragment of the compiler with the schemas of the module's classes. */
    abstract class CompleteFragment : WorkAction<CompleteFragment.Parameters> {
        interface Parameters : WorkParameters {
            val fragment: RegularFileProperty
            val output: RegularFileProperty
            val schemaOverrides: MapProperty<String, String>
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "completeFragment",
                parameters.fragment.get().asFile,
                parameters.output.get().asFile,
                parameters.schemaOverrides.get(),
                warnings(javaClass),
            )
        }
    }

    /** Merges the fragments of a class path into the service's Manifest. */
    abstract class Merge : WorkAction<Merge.Parameters> {
        interface Parameters : WorkParameters {
            val classpath: ConfigurableFileCollection
            val owners: MapProperty<String, String>
            val serviceName: Property<String>
            val defaultServiceName: Property<String>
            val serviceVersion: Property<String>
            val output: RegularFileProperty

            /** Where the service the merged Manifest names goes (`META-INF/wow/service.json`), when set. */
            val serviceBuild: RegularFileProperty
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "merge",
                parameters.classpath.files.toList<File>(),
                parameters.owners.get(),
                parameters.serviceName.orNull,
                parameters.defaultServiceName.get(),
                parameters.serviceVersion.orNull,
                parameters.output.get().asFile,
                warnings(Merge::class.java),
            )
            parameters.serviceBuild.orNull?.let { serviceBuild ->
                call(javaClass.classLoader, "writeServiceBuild", parameters.output.get().asFile, serviceBuild.asFile)
            }
        }
    }

    /** Writes a domain module's peer contract (`ManifestTools.generateContract`). */
    abstract class GenerateContract : WorkAction<GenerateContract.Parameters> {
        interface Parameters : WorkParameters {
            val fragments: ConfigurableFileCollection
            val service: Property<String>
            val contractPackage: Property<String>
            val module: Property<String>
            val unpaired: MapProperty<String, String>
            val peerClasspath: ConfigurableFileCollection
            val output: RegularFileProperty
            val packages: RegularFileProperty
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "generateContract",
                parameters.fragments.files.toList<File>(),
                parameters.service.orNull,
                parameters.contractPackage.orNull,
                parameters.module.get(),
                parameters.unpaired.get(),
                parameters.output.get().asFile,
                parameters.packages.get().asFile,
                parameters.peerClasspath.files.toList<File>(),
                warnings(GenerateContract::class.java),
            )
        }
    }

    /** Assembles the contract an api module's jar carries (`ManifestTools.assembleContract`). */
    abstract class AssembleContract : WorkAction<AssembleContract.Parameters> {
        interface Parameters : WorkParameters {
            val contracts: ConfigurableFileCollection
            val owners: MapProperty<String, String>
            val classes: ConfigurableFileCollection
            val owner: Property<String>
            val output: DirectoryProperty
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "assembleContract",
                parameters.contracts.files.toList<File>(),
                parameters.owners.get(),
                parameters.classes.files.toList<File>(),
                parameters.owner.get(),
                parameters.output.get().asFile,
            )
        }
    }

    /** Writes the OpenAPI document of the service's merged Manifest (`ManifestTools.generateOpenApi`). */
    abstract class GenerateOpenApi : WorkAction<GenerateOpenApi.Parameters> {
        interface Parameters : WorkParameters {
            val manifest: RegularFileProperty
            val output: RegularFileProperty
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "generateOpenApi",
                parameters.manifest.get().asFile,
                parameters.output.get().asFile
            )
        }
    }

    /** Writes the `wow-service` chart's values the service's build knows (`ManifestTools.generateHelmValues`). */
    abstract class GenerateHelmValues : WorkAction<GenerateHelmValues.Parameters> {
        interface Parameters : WorkParameters {
            val manifest: RegularFileProperty
            val classpath: ConfigurableFileCollection
            val output: RegularFileProperty
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "generateHelmValues",
                parameters.manifest.get().asFile,
                parameters.classpath.files.toList<File>(),
                parameters.output.get().asFile,
                warnings(GenerateHelmValues::class.java),
            )
        }
    }

    /** Generates the Kotlin sources of an api module's contract (`ManifestTools.generateContractSources`). */
    abstract class GenerateContractSources : WorkAction<GenerateContractSources.Parameters> {
        interface Parameters : WorkParameters {
            val contracts: ConfigurableFileCollection
            val contractPackages: ConfigurableFileCollection
            val classpath: ConfigurableFileCollection
            val output: DirectoryProperty
            val resources: DirectoryProperty
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "generateContractSources",
                parameters.contracts.files.toList<File>(),
                parameters.contractPackages.files.toList<File>(),
                parameters.classpath.files.toList<File>(),
                parameters.output.get().asFile,
                parameters.resources.get().asFile,
            )
        }
    }

    /** Compares the service's Manifest with its baseline: fails on none (unless auto-initializing locally), on a breaking change and on a stale one. */
    abstract class CheckCompatibility : WorkAction<CheckCompatibility.Parameters> {
        interface Parameters : WorkParameters {
            val baseline: RegularFileProperty
            val manifest: RegularFileProperty
            val report: RegularFileProperty
            val owner: Property<String>
            val classpath: ConfigurableFileCollection
            val autoInitializeBaseline: Property<Boolean>
        }

        override fun execute() {
            val baselineFile = parameters.baseline.get().asFile
            val manifestFile = parameters.manifest.get().asFile
            val reportFile = parameters.report.get().asFile
            val owner = parameters.owner.get()
            val classpath = parameters.classpath.files.toList<File>()
            if (parameters.autoInitializeBaseline.getOrElse(false) && !baselineFile.exists()) {
                call(
                    javaClass.classLoader,
                    "recordBaseline",
                    manifestFile,
                    baselineFile,
                    false,
                    reportFile,
                    owner,
                    classpath,
                    false,
                    warnings(CheckCompatibility::class.java),
                )
                Logging.getLogger(CheckCompatibility::class.java).lifecycle(
                    "Initialized Manifest baseline for {} at {} (first local build; review and commit it).",
                    owner,
                    baselineFile.name,
                )
            }
            call(
                javaClass.classLoader,
                "checkCompatibility",
                baselineFile,
                manifestFile,
                reportFile,
                owner,
                classpath,
            )
        }
    }

    /** Records the service's Manifest as its baseline, on its compatibility line, without its version. */
    abstract class RecordBaseline : WorkAction<RecordBaseline.Parameters> {
        interface Parameters : WorkParameters {
            val manifest: RegularFileProperty
            val baseline: RegularFileProperty
            val allowBreaking: Property<Boolean>
            val discardHistory: Property<Boolean>
            val report: RegularFileProperty
            val owner: Property<String>
            val classpath: ConfigurableFileCollection
        }

        override fun execute() {
            call(
                javaClass.classLoader,
                "recordBaseline",
                parameters.manifest.get().asFile,
                parameters.baseline.get().asFile,
                parameters.allowBreaking.get(),
                parameters.report.get().asFile,
                parameters.owner.get(),
                parameters.classpath.files.toList<File>(),
                parameters.discardHistory.get(),
                warnings(RecordBaseline::class.java),
            )
        }
    }
}
