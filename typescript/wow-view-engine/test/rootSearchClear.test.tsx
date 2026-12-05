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
 * Clearing the search changes the tree only by the search it takes out
 * (#7903). With no search on the root the tree comes back as it was — an
 * `or` root used to gain an `and` wrapper admission never saw, and at the
 * depth budget the view stopped on `filter.tree.too-deep`. When the search
 * leaves a root `and` holding one group that is not an `and`, the wrapper
 * typing put around an `or` goes with it, so an `or` searched and cleared
 * is the `or` again. `withRootSearch` alone reads a `{ and: [or] }` built by
 * hand the same; the search box does not, because it puts the filter in
 * force through `shedOnApply`, which keeps a view saved that way (#7992).
 */

import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it } from 'vitest';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  builtinFieldKindRegistry,
  type FilterLeaf,
  type FilterNode,
  type FilterTree,
  type RecordViewRuntime,
} from '../src/index.js';
import { withRootSearch } from '../src/filter/search.js';
import { validateFilter } from '../src/filter/validate.js';
import { lookedOnly } from '../src/runtime/navigation.js';
import { useSearchBox } from '../src/react/useSearchBox.js';
import { useFilterEditor } from '../src/react/index.js';
import { comparePending } from '../src/runtime/pending.js';
import {
  nextTask,
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

const PAID: FilterLeaf = {
  field: 'status',
  operator: FilterOperator.EQ,
  value: 'PAID',
};
const IN_CN: FilterLeaf = {
  field: 'warehouse',
  operator: FilterOperator.EQ,
  value: 'CN',
};
const search = (value: string): FilterLeaf => ({
  field: 'keyword',
  operator: FilterOperator.SEARCH,
  value,
});
const group = (
  op: FilterTree['op'],
  ...children: FilterNode[]
): FilterTree => ({
  op,
  children,
});
const EITHER = group('or', PAID, IN_CN);
const NOT_PAID = group('nor', PAID);
const BOTH = group('and', PAID, IN_CN);

/** A tree admitted at the depth budget: a leaf on the eighth level. */
function atTheBudget(): FilterTree {
  let inner: FilterTree = group('and', PAID);
  for (let level = 0; level < 5; level += 1) inner = group('and', inner);
  return group('or', inner);
}

function definition() {
  return ordersDefinition({
    fields: [
      ...ordersDefinition().fields,
      { name: 'keyword', label: 'Search orders', kind: 'search' },
    ],
  });
}

function errors(tree: FilterTree): string[] {
  return validateFilter(definition().fields, tree, builtinFieldKindRegistry)
    .filter(issue => issue.severity === 'error')
    .map(issue => issue.code);
}

describe('clearing the root search', () => {
  const deep = atTheBudget();
  // [what, the tree, what clearing gives back, `toBe` when it is that object]
  const rows: [string, FilterTree, FilterTree, boolean][] = [
    // #7903: nothing to take out, so no wrapper and no rewrite.
    ['an or root with no search (#7903)', EITHER, EITHER, true],
    ['an or root at the depth budget (#7903)', deep, deep, true],
    [
      'an or root holding a search composed in it',
      group('or', PAID, search('x')),
      group('or', PAID, search('x')),
      false,
    ],
    ['an empty or root', group('or'), group('or'), false],
    ['an and root with no search', BOTH, BOTH, true],
    // The wrapper typing put around an or goes with the search.
    [
      'an or searched, then cleared',
      withRootSearch(EITHER, 'keyword', 'late'),
      EITHER,
      true,
    ],
    // The cost: a hand-built `{ and: [or] }` beside the search is read the same.
    [
      'a hand-built and around an or, beside a search',
      group('and', EITHER, search('x')),
      EITHER,
      true,
    ],
    [
      'a hand-built and around an or, with no search',
      group('and', EITHER),
      group('and', EITHER),
      false,
    ],
    // What is not the wrapper stays.
    // The cost of keeping a negation wrapped: a root `not x` searched and
    // cleared comes back as the simple tree with one negated condition.
    [
      'a root negation searched, then cleared',
      withRootSearch(NOT_PAID, 'keyword', 'late'),
      group('and', NOT_PAID),
      false,
    ],
    [
      'a negation beside a search',
      group('and', NOT_PAID, search('x')),
      group('and', NOT_PAID),
      false,
    ],
    [
      'a nor of several beside a search',
      group('and', group('nor', PAID, IN_CN), search('x')),
      group('nor', PAID, IN_CN),
      false,
    ],
    [
      'a nor over a group beside a search',
      group('and', group('nor', EITHER), search('x')),
      group('nor', EITHER),
      false,
    ],
    [
      'a group of no known operator beside a search',
      group('and', { op: 'xor', children: [PAID] } as never, search('x')),
      group('and', { op: 'xor', children: [PAID] } as never),
      false,
    ],
    [
      'an and group beside a search',
      group('and', BOTH, search('x')),
      group('and', BOTH),
      false,
    ],
    [
      'an or and a leaf beside a search',
      group('and', EITHER, PAID, search('x')),
      group('and', EITHER, PAID),
      false,
    ],
    [
      'a leaf beside a search',
      group('and', PAID, search('x')),
      group('and', PAID),
      false,
    ],
  ];

  it.each(rows)('%s', (_, tree, expected, same) => {
    const cleared = withRootSearch(tree, 'keyword', '  ');
    if (same) expect(cleared).toBe(expected);
    else expect(cleared).toEqual(expected);
  });

  it('keeps a view admitted at the depth budget admitted (#7903)', () => {
    expect(errors(deep)).toEqual([]);
    expect(errors(withRootSearch(deep, 'keyword', ''))).toEqual([]);
  });
});

describe('a search is still read as looking, whoever built the and', () => {
  const saved = recordConfig();
  const looked = (savedFilter: FilterTree, draftFilter: FilterTree) =>
    lookedOnly(
      {
        saved: { config: { ...saved, filter: savedFilter } },
        draft: { ...saved, filter: draftFilter },
      },
      definition(),
    );
  const rows: [string, FilterTree, FilterTree, boolean][] = [
    ['an or, searched', EITHER, group('and', EITHER, search('x')), true],
    [
      'an or, searched and cleared',
      EITHER,
      withRootSearch(withRootSearch(EITHER, 'keyword', 'x'), 'keyword', ''),
      true,
    ],
    [
      'a hand-built and around an or, searched',
      group('and', EITHER),
      group('and', EITHER, search('x')),
      true,
    ],
    [
      'a hand-built and around an or, searched and cleared',
      group('and', EITHER),
      withRootSearch(group('and', EITHER, search('x')), 'keyword', ''),
      true,
    ],
    [
      'a negated root, searched',
      NOT_PAID,
      group('and', NOT_PAID, search('x')),
      true,
    ],
    ['an empty or, searched', group('or'), group('and', search('x')), true],
    [
      'an or, with a condition added',
      EITHER,
      group('and', EITHER, PAID),
      false,
    ],
  ];

  it.each(rows)('%s', (_, savedFilter, draftFilter, expected) => {
    expect(looked(savedFilter, draftFilter)).toBe(expected);
  });
});

describe('the search box’s ✕ on a view whose root is an or', () => {
  async function opened(filter: FilterTree) {
    const engine = new ViewEngine({
      resources: resourcesOf([definition()], () => testSource()),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'mine',
            definitionId: 'orders',
            title: 'Mine',
            scope: 'personal',
            revision: '1',
            config: recordConfig({ filter, filterMode: 'advanced' }),
          },
        ],
      }),
      environment: testEnvironment().environment,
    });
    const runtime = (await engine.open('mine')) as RecordViewRuntime;
    await nextTask();
    return runtime;
  }

  it('leaves the draft and the filter in force as they were (#7903)', async () => {
    const runtime = await opened(atTheBudget());
    const before = runtime.getSnapshot();
    const { result } = renderHook(() => useSearchBox(runtime));

    act(() => result.current!.clear());

    const state = runtime.getSnapshot();
    expect(state.applied.filter).toBe(before.applied.filter);
    expect(state.draft.filter).toBe(before.draft.filter);
    expect(state.dirty).toBe(false);
  });

  it('gives back the or it searched, not dirty', async () => {
    const runtime = await opened(EITHER);
    const { result } = renderHook(() => useSearchBox(runtime));
    act(() => result.current!.set('late'));
    act(() => result.current!.submit());
    expect(runtime.getSnapshot().applied.filter.op).toBe('and');

    act(() => result.current!.clear());

    const state = runtime.getSnapshot();
    expect(state.applied.filter).toEqual(EITHER);
    expect(state.draft.filter).toEqual(EITHER);
    expect(state.dirty).toBe(false);
  });

  it('keeps a hand-built and around an or as it was saved, not dirty (#7992)', async () => {
    const runtime = await opened(group('and', EITHER));
    const { result } = renderHook(() => useSearchBox(runtime));
    act(() => result.current!.set('late'));
    act(() => result.current!.submit());

    act(() => result.current!.clear());

    const state = runtime.getSnapshot();
    expect(state.applied.filter).toEqual(group('and', EITHER));
    expect(state.draft.filter).toEqual(group('and', EITHER));
    expect(state.dirty).toBe(false);
  });

  const OVER_TEN: FilterLeaf = {
    field: 'amount',
    operator: FilterOperator.GT,
    value: 10,
  };
  const waiting = (runtime: RecordViewRuntime) => {
    const { draft, applied, issues } = runtime.getSnapshot();
    return comparePending(draft, applied, issues).count;
  };

  it('keeps the and in the draft while the search is still in force', async () => {
    const runtime = await opened(EITHER);
    const { result } = renderHook(() => useSearchBox(runtime));
    act(() => result.current!.set('late'));
    act(() => result.current!.submit());

    act(() => result.current!.set(''));

    // One edit waits, the search taken out, and every other path still
    // names what it names in force.
    expect(runtime.getSnapshot().draft.filter).toEqual(group('and', EITHER));
    expect(waiting(runtime)).toBe(1);

    act(() => result.current!.submit());
    const state = runtime.getSnapshot();
    expect(state.applied.filter).toEqual(EITHER);
    expect(state.draft.filter).toEqual(EITHER);
    expect(waiting(runtime)).toBe(0);
  });

  it('lets an applied condition’s ✕ find it in the draft once the box is emptied', async () => {
    const runtime = await opened(EITHER);
    const box = renderHook(() => useSearchBox(runtime)).result;
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    act(() => box.current!.set('late'));
    act(() => box.current!.submit());
    act(() => box.current!.set(''));

    act(() => editor.current.unset([[0]]));

    const state = runtime.getSnapshot();
    expect(state.draft.filter.children[0]).toEqual(
      state.applied.filter.children[0],
    );
    expect(state.draft.filter.children[0]).not.toEqual(EITHER);
  });

  it('keeps both ands when the draft holds a condition beside the group', async () => {
    const runtime = await opened(EITHER);
    const { result } = renderHook(() => useSearchBox(runtime));
    act(() => result.current!.set('late'));
    act(() => result.current!.submit());
    const { draft } = runtime.getSnapshot();
    act(() =>
      runtime.edit({
        filter: {
          ...draft.filter,
          children: [...draft.filter.children, OVER_TEN],
        },
      }),
    );

    act(() => result.current!.clear());

    const state = runtime.getSnapshot();
    expect(state.applied.filter).toEqual(group('and', EITHER));
    expect(state.draft.filter).toEqual(group('and', EITHER, OVER_TEN));
    expect(waiting(runtime)).toBe(1);
  });

  it('leaves a hand-built and around an or as it was when the search never ran', async () => {
    const runtime = await opened(group('and', EITHER));
    const before = runtime.getSnapshot();
    const { result } = renderHook(() => useSearchBox(runtime));
    act(() => result.current!.set('late'));

    act(() => result.current!.clear());

    const state = runtime.getSnapshot();
    expect(state.applied.filter).toBe(before.applied.filter);
    expect(state.draft.filter).toEqual(group('and', EITHER));
    expect(waiting(runtime)).toBe(0);
    expect(state.dirty).toBe(false);
  });

  it('gives back the or a search typed and never run was put beside', async () => {
    const runtime = await opened(EITHER);
    const before = runtime.getSnapshot();
    const { result } = renderHook(() => useSearchBox(runtime));
    act(() => result.current!.set('late'));

    act(() => result.current!.clear());

    const state = runtime.getSnapshot();
    expect(state.applied.filter).toBe(before.applied.filter);
    expect(state.draft.filter).toEqual(EITHER);
    expect(waiting(runtime)).toBe(0);
    expect(state.dirty).toBe(false);
  });
});
