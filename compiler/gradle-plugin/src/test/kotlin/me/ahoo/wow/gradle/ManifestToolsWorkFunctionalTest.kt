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
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import javax.tools.ToolProvider

/**
 * A work item in a real worker (Gradle TestKit), whose class loader Gradle carries the arguments into: the tools here
 * are the test's own, of the name the plugin calls, and write down what reaches them.
 */
class ManifestToolsWorkFunctionalTest {
    @TempDir
    lateinit var root: File

    private fun write(path: String, content: String): File =
        File(root, path).apply { parentFile.mkdirs() }.also { it.writeText(content.trimIndent()) }

    /** The recording tools, compiled into `tools`. */
    private fun recordingTools() {
        val source = write(
            "recording/ManifestTools.java",
            """
            package me.ahoo.wow.manifest.tools;

            import java.io.File;
            import java.io.IOException;
            import java.nio.file.Files;
            import java.util.List;
            import java.util.Map;
            import java.util.function.Consumer;

            public final class ManifestTools {
                public static void merge(
                    List<File> classpath,
                    Map<String, String> owners,
                    String serviceName,
                    String defaultServiceName,
                    String serviceVersion,
                    File output,
                    Consumer<String> warn
                ) throws Exception {
                    warn.accept("merging " + defaultServiceName);
                    // Long enough for a second item that does not wait to look for the output too early.
                    Thread.sleep(500);
                    Files.writeString(output.toPath(), String.join("\n",
                        classpath.getClass().getName() + classpath,
                        owners.getClass().getName() + owners,
                        "serviceName=" + serviceName,
                        "serviceVersion=" + serviceVersion));
                }

                public static void writeServiceBuild(File manifest, File output) throws IOException {
                    output.getParentFile().mkdirs();
                    Files.copy(manifest.toPath(), output.toPath());
                }
            }
            """,
        )
        val classes = File(root, "tools").apply { mkdirs() }
        ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.path, source.path).assert().isZero()
    }

    @Test
    fun `null, an empty list and an empty map should reach the tools in a worker, one item after the other`() {
        recordingTools()
        write("settings.gradle", "rootProject.name = 'shop'")
        write(
            "build.gradle",
            """
            plugins {
                id 'me.ahoo.wow.api'
            }

            tasks.register('probe', me.ahoo.wow.gradle.MergeManifest) {
                tools.from(file('tools'))
                defaultServiceName = 'shop'
                outputFile = layout.buildDirectory.file('manifest.txt')
                serviceResources = layout.buildDirectory.dir('service')
            }
            """,
        )

        val result = GradleRunner.create()
            .withProjectDir(root)
            .withPluginClasspath()
            .withArguments("probe", "--offline", "--stacktrace")
            .forwardOutput()
            .build()

        result.task(":probe")?.outcome.assert().isEqualTo(TaskOutcome.SUCCESS)
        result.output.assert().contains("merging shop")
        val received = "java.util.ArrayList[]\njava.util.LinkedHashMap{}\nserviceName=null\nserviceVersion=null"
        File(root, "build/manifest.txt").readText().assert().isEqualTo(received)
        // The second item read what the first had written.
        File(root, "build/service/${ServiceRole.SERVICE_RESOURCE}").readText().assert().isEqualTo(received)
    }
}
