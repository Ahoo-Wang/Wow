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
  type FieldDefinition,
  type FilterTree,
  type Issue,
} from '../model/index.js';
import {
  isFilterGroup,
  isFilterLeaf,
  issue,
  walkFilter,
} from '../filter/index.js';
import type { ViewQueryState } from './viewRuntimeTypes.js';

/** No query, and none to speak of. */
export const IDLE: ViewQueryState = { status: 'idle' };

/**
 * The scope a view was opened on and cannot take, until the host gives one it
 * can: nothing is asked of the source meanwhile, for the answer would be wider
 * than the page says (D17-5 as amended, #9902).
 */
export class ScopeHold {
  constructor(
    /** The refused scope; `null` while the view is not held. */
    public refused: FilterTree | null,
    private readonly fields: () => readonly FieldDefinition[],
  ) {}

  /** Why no read may leave: the conditions the host asked for, by their fields. */
  get issue(): Issue | null {
    const { refused } = this;
    if (!refused) return null;
    const named = isFilterGroup(refused)
      ? [...walkFilter(refused)].flatMap(({ node }) =>
          isFilterLeaf(node) ? [this.labelOf(node.field)] : [],
        )
      : [];
    return issue('runtime.scope.refused', [], {
      fields: listParam([...new Set(named)]),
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
