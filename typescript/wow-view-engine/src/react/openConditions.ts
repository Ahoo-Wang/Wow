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
 * The condition blocks open over a view's draft that name nothing yet, and
 * the one moment their emptiness becomes true (#7918).
 *
 * A metric's own conditions and an expansion level's gate are optional
 * trees: opening the block that edits one writes nothing, and the draft
 * holds no `filter` until a condition is named — an empty tree is refused
 * (`analysis.metricFilter.empty`, `analysis.elementFilter.empty`), and the
 * analyst has done nothing wrong by opening a block. But a block left open
 * and empty when the draft is put in force or stored is a condition the
 * analyst meant and never wrote: run without it, the number counts every
 * record and the expansion takes every item, with no word. So every press
 * that puts the draft in force or stores it settles first: each open block
 * that names nothing writes the empty group, admission refuses the draft,
 * and the block says why.
 *
 * A block registers while it is open, against the runtime whose draft it
 * edits; `settleOpenConditions` asks each. Kept by runtime, so a hook that
 * applies or saves a runtime settles it without knowing which surface drew
 * the blocks: `useFilterEditor` and `useAnalysisEditor` before `submit`,
 * the refresh interval, `useSaveCommands` before a save or a save-as, and
 * the new-analysis dialog before it puts the draft on a board. The sort
 * pressed on a result header does not: it runs only when nothing but the
 * sort waits, so what it puts in force was already in force. Auto-run does not settle: it is not a press, and it
 * runs the draft as it stands (the block open and empty adds nothing).
 * With no block open it writes nothing at all.
 */
const OPEN = new WeakMap<object, Set<() => void>>();

/** Registers an open block's settle against `runtime`; the result unregisters it. */
export function openCondition(runtime: object, settle: () => void): () => void {
  let blocks = OPEN.get(runtime);
  if (!blocks) {
    blocks = new Set();
    OPEN.set(runtime, blocks);
  }
  blocks.add(settle);
  return () => {
    blocks.delete(settle);
  };
}

/** Writes the empty group for every block open over `runtime` that names nothing. */
export function settleOpenConditions(runtime: object | null | undefined): void {
  if (!runtime) return;
  for (const settle of [...(OPEN.get(runtime) ?? [])]) settle();
}
