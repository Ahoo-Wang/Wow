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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.tools.ManifestJson
import org.gradle.api.Project
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileNotFoundException
import java.util.function.Consumer

/** The work that reaches the Manifest tools ([ManifestToolsWork]): by name, rethrowing what they throw, in work actions. */
class ManifestToolsWorkTest {
    @TempDir
    lateinit var directory: File

    /** A project of [id], the service plugin by default: the domain role on its sources, and the service's. */
    private fun project(kotlin: Boolean = true, id: String = WowPlugin.SERVICE_ID): Project =
        wowProject(directory, kotlin, id)

    @Test
    fun `the work should reach the tools by name and rethrow what they throw`() {
        val output = File(directory, "manifest.json")
        ManifestToolsWork.call(
            javaClass.classLoader,
            "merge",
            emptyList<File>(),
            emptyMap<String, String>(),
            "shop",
            "default",
            null,
            output,
            Consumer<String> { error("No peer contract to warn of: $it") },
        )
            .assert().isEqualTo(0)
        ManifestJson.read(output).service?.name.assert().isEqualTo("shop")
        // The tools' own exception, not the reflective wrapper.
        assertThrows<FileNotFoundException> {
            ManifestToolsWork.call(
                javaClass.classLoader,
                "completeFragment",
                File(directory, "missing.json"),
                output,
                emptyMap<String, String>(),
                Consumer<String> {},
            )
        }
    }

    @Test
    fun `the work actions should complete and merge fragments`() {
        val project = project()
        val skeleton = File(directory, "skeleton.json")
        ManifestJson.write(Manifest(), skeleton)
        val fragment = File(directory, "classes/${Manifest.FRAGMENT_DIRECTORY}/shop.json")
        val complete = project.objects.newInstance(ManifestToolsWork.CompleteFragment.Parameters::class.java).apply {
            this.fragment.set(skeleton)
            output.set(fragment)
            schemaOverrides.set(emptyMap())
        }
        object : ManifestToolsWork.CompleteFragment() {
            override fun getParameters() = complete
        }.execute()
        fragment.isFile.assert().isTrue()

        val manifest = File(directory, "manifest.json")
        val merge = project.objects.newInstance(ManifestToolsWork.Merge.Parameters::class.java).apply {
            classpath.from(File(directory, "classes"))
            defaultServiceName.set("shop")
            serviceVersion.set("1.0.0")
            output.set(manifest)
            serviceBuild.set(File(directory, "service/${ServiceRole.SERVICE_RESOURCE}"))
        }
        object : ManifestToolsWork.Merge() {
            override fun getParameters() = merge
        }.execute()
        ManifestJson.read(manifest).service.assert().isEqualTo(ServiceInfo("shop", "1.0.0"))
        // The service the Manifest names, which the service module's jar carries for the node to compare with.
        File(directory, "service/${ServiceRole.SERVICE_RESOURCE}").readText().assert()
            .isEqualTo("{\n  \"format\" : 1,\n  \"name\" : \"shop\",\n  \"contexts\" : [ ]\n}\n")
        // Without a place for it, the merge writes the Manifest alone.
        val service = File(directory, "service/${ServiceRole.SERVICE_RESOURCE}").apply { delete() }
        merge.serviceBuild.set(null as File?)
        object : ManifestToolsWork.Merge() {
            override fun getParameters() = merge
        }.execute()
        service.exists().assert().isFalse()
        manifest.isFile.assert().isTrue()
    }

    @Test
    fun `the api plugin's schema overrides task should write validated JSON via its work action`() {
        val api = project(kotlin = false, id = WowPlugin.API_ID)
        val extension = api.extensions.getByType(WowApiExtension::class.java)
        val task = api.tasks.getByName(WowPlugin.GENERATE_SCHEMA_OVERRIDES_TASK) as GenerateSchemaOverrides
        val queue = inProcessQueue(api)

        // Empty overrides clear stale files without starting a worker or resolving wowTools.
        val stale = File(directory, "build/wow/schema-overrides/${ApiRole.SCHEMA_OVERRIDES_RESOURCE}")
        stale.apply { parentFile.mkdirs() }.writeText("{}")
        task.tools.files.assert().isEmpty()
        task.generate()
        stale.exists().assert().isFalse()

        stale.apply { parentFile.mkdirs() }.writeText("{}")
        task.submit(queue)
        stale.exists().assert().isFalse()

        val toolsJar = File(directory, "fake-tools.jar").apply { writeBytes(ByteArray(0)) }
        api.dependencies.add(WowPlugin.TOOLS_CONFIGURATION, api.files(toolsJar))
        extension.schemaOverrides.put("sample.Money", """{"type":"string","pattern":"^[0-9]+$"}""")
        task.tools.files.assert().containsExactly(toolsJar)
        task.submit(queue)
        stale.isFile.assert().isTrue()
        stale.readText(Charsets.UTF_8).assert().contains("\"sample.Money\"", "\"pattern\" : \"^[0-9]+$\"")
    }
}
