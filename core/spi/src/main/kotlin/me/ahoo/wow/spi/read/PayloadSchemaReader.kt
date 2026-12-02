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

package me.ahoo.wow.spi.read

import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.ServiceLoader

/**
 * The node's read side as its start asks it (#7725), the floor of what a start compiles: whether the read side
 * compiles what one of the node's own payloads' fragment alone decides of its masks (a state's or an event body's),
 * every custom mask strategy taken as registered, no alias, deprecation or index read. The start (`ManifestLoader`)
 * asks it of each own fragment, so a fragment it refuses fails every node's start, naming the fragment, the payload
 * and the place, whether the node serves reads or publishes its stream ([StateMasks]). A host's start adds the
 * payloads' masks with the application's strategies and, with reads on, the models its query gateways compile.
 *
 * The node's query side implements it (`me.ahoo.wow.query.mask.PayloadSchemaCompiler`, the compile `PayloadMasks`
 * runs), found on the class path ([load]): the runtime does not depend on the query side. A node without one has no
 * read side to refuse a payload, and its start asks nothing.
 */
@InternalWowApi
fun interface PayloadSchemaReader {
    /**
     * Why the read side refuses the schema [schema] (`#/$defs/<key>`) of a payload of the context [context], [defs]
     * holding it and what it refers to, in the words of the payload's first read, which names its places below
     * `state`, whatever the payload; null when it compiles it. Anything it throws is a defect of the read side, not a
     * refusal of the schema: the start fails with it as itself, naming the fragment and the payload.
     */
    fun refusal(defs: Map<String, Any?>, context: String, schema: String): String?

    @InternalWowApi
    companion object {
        /** The readers of the modules on [classLoader] (`META-INF/services/me.ahoo.wow.spi.read.PayloadSchemaReader`). */
        @JvmStatic
        fun load(classLoader: ClassLoader): List<PayloadSchemaReader> =
            ServiceLoader.load(PayloadSchemaReader::class.java, classLoader).sortedBy { it.javaClass.name }
    }
}
