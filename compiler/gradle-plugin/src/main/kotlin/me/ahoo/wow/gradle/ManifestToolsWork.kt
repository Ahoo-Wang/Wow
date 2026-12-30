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

import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.workers.WorkAction
import org.gradle.workers.WorkParameters
import org.gradle.workers.WorkQueue
import java.io.Serializable
import java.lang.reflect.InvocationTargetException
import java.util.function.Consumer

/**
 * The work the plugin hands to its isolated workers. The tools (`wow-manifest-tools`: `me.ahoo.wow.manifest.tools.ManifestTools`,
 * with Jackson and the kernel) are on the worker's class path only, never on the plugin's, so a work item names the
 * tool it calls ([Call]), reaches it from its own class loader, and passes JDK types only.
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
     * Submits one call of the tool [method] to [queue], with [arguments] in the tool's order: a task's own properties
     * (`null` for one that has no value) or plain values. With [warn], the tool takes a last argument, which hears
     * what it warns of. The items of a queue run side by side, so one that needs what another writes is submitted
     * after [WorkQueue.await].
     */
    fun submit(queue: WorkQueue, method: String, vararg arguments: Any?, warn: Boolean = false) {
        val values = arguments.mapTo(ArrayList<Any?>()) { jdkValue(it) }
        queue.submit(Call::class.java) { parameters ->
            parameters.method.set(method)
            parameters.arguments.set(Arguments(values))
            parameters.warn.set(warn)
        }
    }

    /** [argument] as the tools take it: they know no Gradle type, and a worker no collection of Gradle's libraries. */
    private fun jdkValue(argument: Any?): Any? = when (argument) {
        is Provider<*> -> jdkValue(argument.orNull)
        is FileSystemLocation -> argument.asFile
        is FileCollection -> ArrayList<Any?>(argument.files)
        is Collection<*> -> ArrayList<Any?>(argument)
        is Map<*, *> -> LinkedHashMap<Any?, Any?>(argument)
        else -> argument
    }

    /** The arguments of a [Call] as one value, since a `ListProperty` takes no `null`. */
    class Arguments(val values: ArrayList<Any?>) : Serializable {
        private companion object {
            private const val serialVersionUID: Long = 1L
        }
    }

    /** One call of a tool, in a worker. */
    abstract class Call : WorkAction<Call.Parameters> {
        interface Parameters : WorkParameters {
            val method: Property<String>
            val arguments: Property<Arguments>
            val warn: Property<Boolean>
        }

        override fun execute() {
            val arguments = ArrayList<Any?>(parameters.arguments.get().values)
            if (parameters.warn.get()) {
                arguments.add(warnings())
            }
            call(javaClass.classLoader, parameters.method.get(), *arguments.toTypedArray())
        }

        /**
         * What the tools tell of a peer contract they read leniently (a value of a newer Wow left out), or of a
         * state's class they could not probe, as a JDK type the worker's class loader shares: each a warning of the
         * build's log.
         */
        private fun warnings(): Consumer<String> {
            val logger = Logging.getLogger(Call::class.java)
            return Consumer { logger.warn(it) }
        }
    }
}
