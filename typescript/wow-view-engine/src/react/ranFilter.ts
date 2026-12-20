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

import type { FilterTree, ViewConfig } from '../model/index.js';
import type { ViewRuntimeState } from '../runtime/index.js';

/**
 * The conditions the rows on screen ran under: the result's own question
 * (`ViewResult.own`), or `applied`, what is in force, while nothing has
 * answered yet.
 * What Apply promoted since is not it — the rows stay while the next answer
 * is on its way, and after it failed — so a press on a row asks under this
 * (#9918).
 */
export function ranFilter(
  state: Pick<ViewRuntimeState<ViewConfig>, 'result'>,
  applied: FilterTree,
): FilterTree {
  const own = state.result?.own;
  return own && own.kind !== 'dashboard' ? own.filter : applied;
}
