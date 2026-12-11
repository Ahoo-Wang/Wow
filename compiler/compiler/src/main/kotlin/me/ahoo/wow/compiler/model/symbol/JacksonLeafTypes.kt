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

package me.ahoo.wow.compiler.model.symbol

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.manifest.ContractShapes.Shape

/** The types the compiler reads as no bean ([QueryBeans]), each with the shape Jackson writes it in. */
@InternalWowApi
object JacksonLeafTypes {
    /**
     * The supertypes, by qualified name, one of which makes a class no bean, with the shape Jackson writes it in: what
     * Jackson writes before it looks for a bean (a container, a map and its entry, a reference, text, a number, a date,
     * a time zone, a stream, a path, an address, a byte buffer, a charset, a class loader), a throwable, and Jackson's
     * own: a tree and a class that serializes itself, Jackson 3's and Jackson 2's (which Jackson 3 writes as a bean of
     * its getters, and the Manifest's generator refuses).
     */
    val LEAF_SUPERTYPES: Map<String, Shape> = mapOf(
        "kotlin.collections.Collection" to Shape.CONTAINER,
        "java.util.Collection" to Shape.CONTAINER,
        "kotlin.collections.Map" to Shape.CONTAINER,
        "java.util.Map" to Shape.CONTAINER,
        "kotlin.collections.Map.Entry" to Shape.CONTAINER,
        "java.util.Map.Entry" to Shape.CONTAINER,
        "kotlin.CharSequence" to Shape.SCALAR,
        "java.lang.CharSequence" to Shape.SCALAR,
        "kotlin.Number" to Shape.SCALAR,
        "java.lang.Number" to Shape.SCALAR,
        "kotlin.Throwable" to Shape.UNKNOWN,
        "java.lang.Throwable" to Shape.UNKNOWN,
        "java.util.Date" to Shape.SCALAR,
        "java.util.Calendar" to Shape.SCALAR,
        "java.util.TimeZone" to Shape.SCALAR,
        "java.util.stream.BaseStream" to Shape.CONTAINER,
        "java.nio.ByteBuffer" to Shape.SCALAR,
        "java.nio.file.Path" to Shape.SCALAR,
        "java.nio.charset.Charset" to Shape.SCALAR,
        "java.net.InetAddress" to Shape.SCALAR,
        "java.net.InetSocketAddress" to Shape.SCALAR,
        "java.lang.ClassLoader" to Shape.UNKNOWN,
        "java.util.Optional" to Shape.REFERENCE,
        "java.util.concurrent.atomic.AtomicReference" to Shape.REFERENCE,
        "tools.jackson.databind.JsonNode" to Shape.TREE,
        "tools.jackson.core.TreeNode" to Shape.TREE,
        "tools.jackson.databind.JacksonSerializable" to Shape.VALUE,
        "com.fasterxml.jackson.databind.JsonNode" to Shape.UNKNOWN,
        "com.fasterxml.jackson.core.TreeNode" to Shape.UNKNOWN,
        "com.fasterxml.jackson.databind.JsonSerializable" to Shape.UNKNOWN,
    )

    /** Wow's own classes its JSON writes by a serializer of its own (a mix-in's or a module's), not as beans. */
    val WOW_WRITTEN: Map<String, Shape> = listOf(
        "me.ahoo.wow.api.aggregate.AggregateRef",
        "me.ahoo.wow.spi.log.Transport",
        "me.ahoo.wow.spi.state.PublishedState",
        "me.ahoo.wow.spi.state.StateEventPayload",
    ).associateWith { Shape.VALUE }

    /** The platform's packages, whose classes are no application's: Kotlin's and the JDK's. */
    val PLATFORM_PACKAGES = listOf("kotlin.", "java.", "javax.")

    /**
     * The packages a query path never continues into: the platform's and Jackson 3's own, whose classes are no
     * application's beans. The Manifest's generation walks none of them either (`WrittenShapes.UNWALKED_PACKAGES` in
     * `wow-manifest-tools`), so it checks no path below one against the schema.
     */
    val UNWALKED_PACKAGES = PLATFORM_PACKAGES + "tools.jackson."
}
