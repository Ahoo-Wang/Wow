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

@file:JvmName("ClassNames")

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * The schema keyword naming the JVM class a value is written from, by its binary name: contracts, runtimes and
 * clients read it from `$defs` whenever they need a payload's JVM class (command/event decoding, state views, peer
 * resolution). It is the service's internals, so the public port's documents leave it out ([withoutClassNames]); the
 * contract and the internal port keep it. The keys of `$defs` are neutral, stable model names in every document.
 */
@InternalWowApi
const val CLASS_KEYWORD: String = "x-wow-class"

/**
 * The schema keyword saying which names Wow's JSON passes over in an object of the JVM class without telling:
 * `unlisted`, those the class does not list (`@JsonIncludeProperties`), or `unknown`, those it has no property of
 * (`@JsonIgnoreProperties(ignoreUnknown = true)`), which only a command's reader does. A build asks it of the baseline,
 * to tell which fields a node of the release before leaves out without knowing. The service's internals as
 * [CLASS_KEYWORD] is, so the public port's documents leave it out too.
 */
@InternalWowApi
const val PASSES_OVER_KEYWORD: String = "x-wow-passes-over"

/**
 * What to do about two classes of a context whose schemas would have one key of `$defs`, which a module's build and the
 * merge of two modules refuse alike: a key says what its definition is, so nothing numbers the second.
 */
@InternalWowApi
const val SAME_NAME_ADVICE: String = "give one of the two another name with @Name, on the class or on one that encloses " +
    "it (a state is keyed by its aggregate, so name the other one); when neither is yours to name, hold a type of your " +
    "own in place of one of them."

/** The JVM binary class name of the schema [key] in [defs] (`x-wow-class`), or null when absent. */
@InternalWowApi
fun classNameOf(key: String, defs: Map<String, Any?>): String? =
    (defs[key] as? Map<*, *>)?.get(CLASS_KEYWORD) as? String

/** The JVM binary class name of the schema reference [ref] in [defs] (`x-wow-class`), or null when absent. */
@InternalWowApi
fun schemaClassName(ref: String, defs: Map<String, Any?>): String? =
    if (Manifest.isSchemaRef(ref)) classNameOf(Manifest.schemaKey(ref), defs) else null

/**
 * This Manifest without what the schemas of its `$defs` say of the JVM classes, [CLASS_KEYWORD] and
 * [PASSES_OVER_KEYWORD]: what the public port serves.
 */
@InternalWowApi
fun Manifest.withoutClassNames(): Manifest =
    copyWith(defs = defs.mapValues { (_, schema) -> withoutClassNames(schema) })

private fun withoutClassNames(node: Any?): Any? = when (node) {
    is Map<*, *> -> node.filterKeys { it != CLASS_KEYWORD && it != PASSES_OVER_KEYWORD }
        .mapValues { (_, value) -> withoutClassNames(value) }
    is List<*> -> node.map(::withoutClassNames)
    else -> node
}
