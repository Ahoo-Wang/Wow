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

import io.mockk.every
import io.mockk.mockk
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.workers.WorkQueue
import java.io.File

/**
 * A work queue that runs each item in process as it is submitted, as the worker would; [calls] takes the tools' names,
 * and `await` where the task waits for them.
 */
internal fun inProcessQueue(project: Project, calls: MutableList<String> = mutableListOf()): WorkQueue {
    val queue = mockk<WorkQueue>()
    every { queue.submit(ManifestToolsWork.Call::class.java, any()) } answers {
        val work = project.objects.newInstance(ManifestToolsWork.Call.Parameters::class.java)
        secondArg<Action<ManifestToolsWork.Call.Parameters>>().execute(work)
        calls += work.method.get()
        object : ManifestToolsWork.Call() {
            override fun getParameters() = work
        }.execute()
    }
    every { queue.await() } answers { calls.add("await") }
    return queue
}

/** A project of [id] in [directory]: the domain role on its sources, and the service's (`WowPlugin.SERVICE_ID`). */
internal fun wowProject(directory: File, kotlin: Boolean, id: String): Project = ProjectBuilder.builder()
    .withProjectDir(directory)
    .withName("shop")
    .build()
    .also { project ->
        project.version = "1.2.3"
        project.pluginManager.apply(id)
        if (kotlin) {
            project.pluginManager.apply("org.jetbrains.kotlin.jvm")
        }
    }
