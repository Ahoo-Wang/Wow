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

/**
 * Wording, by key.
 *
 * The model carries `code` and `params` and no copy at all, which is what
 * lets an application translate or reword any of it. This is the other half
 * of that decision: without a catalogue the codes reach the screen, and
 * `record.summary.unsupported` is not a sentence anybody should read.
 *
 * Two namespaces share one flat map: an issue's `code`, and a `label.*` key
 * for the text a component writes itself. A missing key falls back to the key,
 * so a gap shows up as the code it always used to show rather than as nothing.
 *
 * A host's overrides stay a plain string map: it may key wording of its own
 * off the same catalogue, and nothing here ever reads a key it did not ship.
 * The catalogues the package ships are of this type too, so which keys they
 * hold is no part of their declaration (`MessageKey` is).
 */
export type ViewMessages = Readonly<Record<string, string>>;
