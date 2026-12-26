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

import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector

/**
 * A [SchemaIntrospector] for a test, a run of its own with models of its own. Main code constructs the one
 * [WrittenModels] of a run in [ManifestTools.completeFragment] and passes it at each call, so a call cannot forget it.
 */
internal fun SchemaIntrospector(
    classLoader: ClassLoader,
    schemaOverrides: Map<String, String> = emptyMap(),
): SchemaIntrospector = SchemaIntrospector(classLoader, schemaOverrides, WrittenModels())
