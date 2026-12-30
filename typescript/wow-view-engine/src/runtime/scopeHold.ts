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

import {
  listParam,
  type DataViewDefinition,
  type FieldDefinition,
  type FilterTree,
  type Issue,
} from '../model/index.js';
import {
  isFilterGroup,
  isFilterLeaf,
  issue,
  walkFilterShape,
} from '../filter/index.js';
import { dequal } from 'dequal';
import type { ViewQueryState } from './viewRuntimeTypes.js';

/** The most nodes of a refused scope walked to name its fields. */
const NAMED_NODES = 1_000;

/** What a refused scope is called where none of its conditions can be read. */
const SCOPE = 'scopeFilter';

/** A view that may be held (`DataViewRuntime`). */
interface Holding {
  readonly hold: Pick<ScopeHold, 'refused'>;
}

/**
 * The scope a view is held by, or the one in force: what is opened from it runs
 * under, so that nothing opened from a held view is wider than its page.
 * @experimental
 */
export function scopeHandedOn(runtime: {
  readonly scopeFilter: FilterTree | null;
}): FilterTree | null {
  // A data view's hold is its own (`DataViewRuntime.hold`), not published.
  const { hold } = runtime as Partial<Holding>;
  return hold?.refused ?? runtime.scopeFilter;
}

/** No query, and none to speak of. */
export const IDLE: ViewQueryState = { status: 'idle' };

/**
 * Whether a view whose applied config was refused at opening should execute
 * once a newer descriptor admits it: newly admitted, with neither a result
 * nor an in-flight/settled request (#10671).
 */
export function shouldRunAfterRenarrow(
  wasAdmitted: boolean,
  isAdmitted: boolean,
  state: {
    readonly result: unknown;
    readonly query: { readonly requestId?: string };
  },
): boolean {
  return (
    !wasAdmitted &&
    isAdmitted &&
    state.result === null &&
    state.query.requestId === undefined
  );
}

/**
 * State patch applied when a newer descriptor says otherwise of hidden groups
 * than the one an analysis was asked under (`AnalysisCapability.hidesGroups`,
 * #10806): the answer on screen, or on its way, read each group it lacks by
 * the old word — as 0 where it is not known — so it is dropped, and asked
 * again as one never run is (`shouldRunAfterRenarrow`). `null` where the word
 * stands, for a record view, and for an analysis nobody has asked yet.
 */
export function misreadGroups(
  before: Pick<DataViewDefinition, 'analysis'>,
  now: Pick<DataViewDefinition, 'analysis'>,
  state: {
    readonly applied: { readonly kind: string };
    readonly result: unknown;
    readonly query: Pick<ViewQueryState, 'status'>;
  },
): { result: null; query: ViewQueryState } | null {
  const moved =
    (before.analysis?.hidesGroups === true) !==
    (now.analysis?.hidesGroups === true);
  const answered = state.result !== null || state.query.status === 'loading';
  return moved && answered && state.applied.kind === 'analysis'
    ? { result: null, query: IDLE }
    : null;
}

/**
 * `current`, saying of hidden groups what `inForce` says
 * (`AnalysisCapability.hidesGroups`), for a definition kept because the
 * source's descriptor contradicts the declared one: what it says of its
 * answers holds all the same. `current` itself where they agree, and where
 * `inForce` has no analysis to say it: a mark is never taken off unsaid.
 */
export function syncHidesGroups(
  current: DataViewDefinition,
  inForce: DataViewDefinition | undefined,
): DataViewDefinition {
  const { analysis } = current;
  if (!analysis || !inForce?.analysis) return current;
  const hidesGroups = inForce.analysis.hidesGroups === true;
  return (analysis.hidesGroups === true) === hidesGroups
    ? current
    : { ...current, analysis: { ...analysis, hidesGroups } };
}

/**
 * State patch applied when a new scope filter takes effect: drops any stale
 * result and request while the applied config is unadmitted (#10671).
 */
export function scopeQueryPatch(
  admitted: boolean,
  held: boolean,
): { result?: null; query?: ViewQueryState } {
  return !admitted
    ? { result: null, query: IDLE }
    : held
      ? { query: IDLE }
      : {};
}

/**
 * The scope a view was opened on and cannot take, until the host gives one it
 * can: nothing is asked of the source meanwhile, for the answer would be wider
 * than the page says (D17-5 as amended, #9902). It is asked again on every
 * apply (what the view and the scope broke together may hold now) and every
 * new reading of the definition (what the source admits now may take it).
 */
export class ScopeHold {
  constructor(
    /** The refused scope; `null` while the view is not held. */
    public refused: FilterTree | null,
    private readonly fields: () => readonly FieldDefinition[],
  ) {}

  /**
   * Holds `tree`, asked again and refused: the query state the view is to
   * show, or `null` where it shows that already.
   */
  again(
    tree: FilterTree | null,
    broken: boolean,
    { query: now }: { readonly query: ViewQueryState },
  ): ViewQueryState | null {
    this.refused = tree;
    const query = this.query(broken);
    return dequal(query, now) ? null : query;
  }

  /** Why no read may leave: the conditions the host asked for, by their fields. */
  get issue(): Issue | null {
    const { refused } = this;
    if (!refused) return null;
    const named: string[] = [];
    let nodes = 0;
    // A tree past every limit, or one holding itself, names itself too.
    for (const { node, depth } of isFilterGroup(refused)
      ? walkFilterShape(refused)
      : []) {
      if ((nodes += 1) > NAMED_NODES || depth > NAMED_NODES) {
        named.length = 0;
        break;
      }
      if (isFilterLeaf(node)) named.push(this.labelOf(node.field));
    }
    // A tree of no condition that can be read names itself.
    return issue('runtime.scope.refused', [], {
      fields: listParam(named.length > 0 ? [...new Set(named)] : [SCOPE]),
    });
  }

  /**
   * The query state, in the place of the result nobody asked for. A config
   * with errors of its own (`isInvalid`) says those first: they stop it
   * whatever the scope.
   */
  query(isInvalid = false): ViewQueryState {
    const error = isInvalid ? null : this.issue;
    return error ? { status: 'error', error } : IDLE;
  }

  private labelOf(name: string): string {
    return this.fields().find(each => each.name === name)?.label ?? name;
  }
}
