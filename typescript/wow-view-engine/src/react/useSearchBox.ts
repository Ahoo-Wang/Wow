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

import { useCallback } from 'react';
import type { ViewRuntime } from '../runtime/index.js';
import {
  rootSearch,
  searchFieldOf,
  unwrapLoneGroup,
  withRootSearch,
  withoutSearchLeaf,
} from '../filter/index.js';
import type { DataViewConfig, FieldDefinition } from '../model/index.js';
import { FilterOperators } from '../model/index.js';
import { useViewRuntime } from './useViewRuntime.js';

/**
 * A view's search, kept on hand rather than behind the conditions editor.
 *
 * Searching an error used to take five steps — open the conditions, add
 * one, tick the search field, close the list, type — for the one condition
 * an operator reaches for first. When the definition declares a search
 * field (`kind: 'search'`), this is its box: the search condition on the
 * draft's root (`rootSearch`), edited in place (`withRootSearch`), the same
 * condition the editor shows as a pill and the applied bar reads back.
 */
export interface SearchBoxController {
  /** The definition's search field: its label names the box. */
  field: FieldDefinition;
  /** The search in the draft, as typed. */
  value: string;
  /** The search in force — what the rows on screen were found by. */
  applied: string;
  /**
   * The definition searches a phrase, and the source matches words only, so
   * the search is by words (capabilities.md 4.2, `capability.search.as-terms`):
   * the box says so where a reader looks before typing.
   */
  byWords: boolean;
  /** Edits the draft's search; blank takes the condition away. */
  set(text: string): void;
  /** Puts the draft in force — Enter in the box. */
  submit(): void;
  /** Takes the search away, and the rows found by it with it. */
  clear(): void;
}

export function useSearchBox(
  runtime: ViewRuntime<DataViewConfig> | null,
): SearchBoxController | null {
  const state = useViewRuntime(runtime);
  const set = useCallback(
    (text: string) => {
      if (runtime) searchInDraft(runtime, text);
    },
    [runtime],
  );
  const submit = useCallback(() => {
    if (runtime) searchInForce(runtime);
  }, [runtime]);
  const clear = useCallback(() => {
    if (!runtime) return;
    searchInDraft(runtime, '');
    searchInForce(runtime);
  }, [runtime]);
  const field = runtime ? searchFieldOf(runtime.definition.fields) : null;
  if (!runtime || !state || !field) return null;
  return {
    field,
    value: rootSearch(state.draft.filter, field.name),
    applied: rootSearch(state.applied.filter, field.name),
    byWords: (runtime.definition.narrowing?.findings ?? []).some(
      found =>
        found.code === 'capability.search.as-terms' &&
        found.params?.field === field.name,
    ),
    set,
    submit,
    clear,
  };
}

/**
 * Writes `text` as the draft's root search, where the definition has one.
 *
 * Blank takes the search out of the draft. The wrapper typing put around an
 * `or` leaves with it only where the filter in force has none: while the
 * filter in force still holds the search inside its own `and`, the draft
 * keeps that `and` too, so what compares the two trees path by path (the
 * pending count, an applied condition's ✕) still finds every condition
 * where it is.
 */
function searchInDraft(runtime: ViewRuntime<DataViewConfig>, text: string) {
  const field = searchFieldOf(runtime.definition.fields);
  if (!field) return;
  const { draft, applied } = runtime.getSnapshot();
  if (text.trim().length > 0) {
    runtime.edit({ filter: withRootSearch(draft.filter, field.name, text) });
    return;
  }
  const left = withoutSearchLeaf(draft.filter, field.name);
  runtime.edit({
    filter:
      left !== draft.filter && applied.filter.op !== FilterOperators.AND
        ? unwrapLoneGroup(left)
        : left,
  });
}

/**
 * Puts the draft's search in force, and nothing else with it: Enter in the
 * box and its ✕ are the search's own, and a condition still waiting in the
 * editor is not theirs to run. They applied the whole draft before, so a
 * search also ran whatever else had been left undecided.
 *
 * A blank search taken out of force takes the wrapper around an `or` with
 * it only when the draft can shed its own the same way, so the two trees
 * keep one shape: with a condition added beside the group in the draft,
 * both keep their `and`.
 */
function searchInForce(runtime: ViewRuntime<DataViewConfig>) {
  const field = searchFieldOf(runtime.definition.fields);
  if (!field) return;
  const { draft, applied } = runtime.getSnapshot();
  const text = rootSearch(draft.filter, field.name);
  if (text.trim().length > 0) {
    runtime.apply({
      filter: withRootSearch(applied.filter, field.name, text),
    });
    return;
  }
  const left = withoutSearchLeaf(applied.filter, field.name);
  const inForce = unwrapLoneGroup(left);
  const drafted = unwrapLoneGroup(draft.filter);
  if (left !== applied.filter && inForce !== left && drafted !== draft.filter) {
    runtime.edit({ filter: drafted });
    runtime.apply({ filter: inForce });
    return;
  }
  runtime.apply({ filter: left });
}
