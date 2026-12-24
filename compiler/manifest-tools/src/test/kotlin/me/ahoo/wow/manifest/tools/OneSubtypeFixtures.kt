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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import java.io.File

/** The releases of #8960's tests: a stored body that holds a holder's `payment` as the generator writes it. */
object OneSubtypeFixtures {
    const val UNREADABLE = "leave the service's own stored history unreadable, which no version allows"
    private const val OWNER = "project ':shop-server'"

    /** The stored body that holds `payment`: an event's, or a command's that the cart schedules. */
    enum class Member(val path: String) {
        EVENT("${CompatibilityFixtures.CART}.events[ItemAdded]"),
        COMMAND("${CompatibilityFixtures.CART}.commands[AddItem]"),
        ;

        /** A release whose stored body holds [holder]'s `payment`, at [version]; is that `payment` when [root]. */
        fun manifest(holder: Class<*>, version: String, root: Boolean = false): Manifest {
            val (payment, defs) = payment(holder)

            @Suppress("UNCHECKED_CAST")
            val body = if (root) {
                payment as Map<String, Any?>
            } else {
                schema("productId" to STRING, "payment" to payment, required = listOf("productId"))
            }
            val manifest = when (this) {
                EVENT -> BASELINE.def("shop.ItemAdded", body)
                COMMAND -> BASELINE.cart { it.copyWith(schedules = listOf("shop.cart.AddItem")) }
                    .def("shop.AddItem", body + (CLASS_KEYWORD to "shop.AddItem"))
            }
            @Suppress("UNCHECKED_CAST")
            return defs.entries.fold(manifest) { result, (key, schema) -> result.def(key, schema as Map<String, Any?>) }
                .copyWith(service = ServiceInfo("shop-service", version))
        }
    }

    /** `payment` as the generator writes the holder's, the definitions it refers to beside it. */
    private fun payment(holder: Class<*>): Pair<Any?, Map<String, Any?>> {
        val loader = OneSubtypeFixtures::class.java.classLoader
        val defs = SchemaIntrospector(loader).complete(stateFragment(holder)).defs
        val state = defs.values.map { it as Map<*, *> }.single { it[CLASS_KEYWORD] == holder.name }
        return (state["properties"] as Map<*, *>)["payment"] to defs.filterValues { it !== state }
    }

    /** The files of one build. */
    class Build(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        fun write(manifest: Manifest) = ManifestJson.write(manifest, current)

        fun record(discardHistory: Boolean = false) = ManifestTools.recordBaseline(
            current,
            baseline,
            allowBreaking = true,
            recordReport,
            OWNER,
            discardHistory = discardHistory,
        )

        fun check() = ManifestTools.checkCompatibility(baseline, current, report, OWNER)

        /** Has the baseline say of no class what it gives up, as one a Wow before #10338 recorded. */
        fun unsaid() = baseline.writeText(baseline.readText().replace(Regex("\"x-wow-given-up\" : \\[[^]]*],\\s*"), ""))

        /** The fields the baseline keeps as removed from [member]'s stored body. */
        fun fields(member: Member): Set<String> = Baseline.read(baseline).let { baseline ->
            when (member) {
                Member.EVENT -> baseline.eventTombstones["shop.cart.ItemAdded"]?.fields
                Member.COMMAND -> baseline.storedCommands["shop.cart.AddItem"]?.fields
            }.orEmpty().keys
        }
    }
}
