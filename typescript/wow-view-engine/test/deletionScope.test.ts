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

/*
 * A query that carries a deletion condition is not given Wow's default
 * ("not deleted") — but only where Wow reads one: at the root, or down its
 * AND chain (`QueryModelProfile.defaultScope`). Under OR or NOR the server
 * still adds the default, so the bar says so and the in-memory source
 * answers so (#9923, the owner's decision of 2026-12-20). Nothing is
 * refused.
 */

import { DeletionState, FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileFilter,
  impliedDeletion,
} from '../src/filter/index.js';
import type {
  FieldDefinition,
  FilterNode,
  FilterTree,
} from '../src/model/index.js';
import { withDeletionDefault } from '../src/testing/filter.js';

const fields: FieldDefinition[] = [
  { name: '@deleted', label: 'Deleted', kind: 'deletion' },
  { name: 'status', label: 'Status', kind: 'string' },
];
const context = { now: new Date('2026-09-21T00:00:00Z'), timeZone: 'UTC' };

const deletion = (value: string): FilterNode => ({
  field: '@deleted',
  operator: FilterOperator.DELETION,
  value,
});
const failed: FilterNode = {
  field: 'status',
  operator: FilterOperator.EQ,
  value: 'FAILED',
};
const and = (...children: FilterNode[]): FilterTree => ({
  op: 'and',
  children,
});

const NOT_ANSWERED: [string, FilterTree][] = [
  ['under OR', { op: 'or', children: [failed, deletion(DeletionState.ALL)] }],
  ['under NOR', { op: 'nor', children: [deletion(DeletionState.ACTIVE)] }],
  [
    'under a NOR of a NOR',
    {
      op: 'nor',
      children: [{ op: 'nor', children: [deletion(DeletionState.ALL)] }],
    },
  ],
  [
    'under OR inside the AND chain',
    and({ op: 'or', children: [failed, deletion(DeletionState.ALL)] }),
  ],
];
const ANSWERED: [string, FilterTree][] = [
  ['at the root', and(deletion(DeletionState.ALL))],
  ['down the AND chain', and(failed, and(deletion(DeletionState.DELETED)))],
  // A group of one operand is sent as that operand, save a NOR.
  ['alone under OR', { op: 'or', children: [deletion(DeletionState.DELETED)] }],
  [
    'under OR beside a blank condition',
    {
      op: 'or',
      children: [
        { field: 'status', operator: FilterOperator.EQ, value: '' },
        deletion(DeletionState.DELETED),
      ],
    },
  ],
  [
    'alone under OR inside the AND chain',
    and({ op: 'or', children: [deletion(DeletionState.ALL)] }),
  ],
  [
    'in an AND alone under OR',
    { op: 'or', children: [and(deletion(DeletionState.ALL), failed)] },
  ],
];

const implied = (tree: FilterTree) =>
  impliedDeletion(fields, [tree], builtinFieldKindRegistry).length > 0;
const defaulted = (tree: FilterTree) => {
  const compiled = compileFilter(
    fields,
    tree,
    builtinFieldKindRegistry,
    context,
  );
  return JSON.stringify(withDeletionDefault(compiled)).includes(
    '"deleted":{"$ne":true}',
  );
};

describe('where a deletion condition answers the default (#9923)', () => {
  it.each(NOT_ANSWERED)('does not answer it %s', (_where, tree) => {
    expect(implied(tree)).toBe(true);
    expect(defaulted(tree)).toBe(true);
  });

  it.each(ANSWERED)('answers it %s', (_where, tree) => {
    expect(implied(tree)).toBe(false);
    expect(defaulted(tree)).toBe(false);
  });
});
