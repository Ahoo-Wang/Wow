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

/**
 * Which way a schema's values flow: an [INPUT] is what old clients send, such as a command or a
 * route's request, so it may only accept more; an [OUTPUT] is what old clients read, such as a route's response, so it
 * may only produce less: a type widened, an enum value added, a field made optional or an alternative added breaks
 * it, and a required field added or an optional one removed does not. A [STORED] schema is what the service's own
 * records were written with, an event's or a state's, which it reads back: an input for the structure, but no stored
 * record is checked against a constraint (a bound, a `pattern`, a `multipleOf`), so a constraint changed either way
 * is additive there; whether it breaks is its readers' to say, an [OUTPUT]'s. What it refuses of a stored record is
 * [ChangeKind.UNREADABLE], what its caller decides for a state (a cache, replayed) and an event's raised revision (read
 * through its upgrades). An [INPUT] and a [STORED] schema are read,
 * so neither requires a `readOnly` property; an [OUTPUT] requires what `required` lists.
 */
enum class SchemaDirection { INPUT, OUTPUT, STORED }
