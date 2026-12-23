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
 * Removing the last condition beside an `or` group leaves `{ and: [or] }`
 * (#7992). Where that tree is put in force, the wrapper is shed from the
 * filter in force and from the draft together (`shedOnApply`, through
 * `DataViewRuntime.apply`), whichever gesture removed the condition: the
 * editor's ✕, the applied bar's ✕, the search box's ✕, the unavailable fix,
 * a handed condition taken back. A view saved as `{ and: [or] }` keeps it.
 */

import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  FilterOperator,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  builtinFieldKindRegistry,
  compileFilter,
  type DataViewConfig,
  type DataViewDefinition,
  type FilterLeaf,
  type FilterNode,
  type FilterTree,
  type RecordViewRuntime,
  type ViewRuntime,
} from '../src/index.js';
import { isSimpleTree, type FilterPath } from '../src/filter/index.js';
import { shedOnApply, shedsWrapper } from '../src/filter/search.js';
import { useFilterEditor } from '../src/react/index.js';
import { useSearchBox } from '../src/react/useSearchBox.js';
import { lastFirst } from '../src/react/filterTree.js';
import { useHandedRemoval } from '../src/react/workbench/handOver.js';
import { withHandedFilter } from '../src/runtime/navigation.js';
import { comparePending } from '../src/runtime/pending.js';
import {
  nextTask,
  ordersDefinition,
  recordConfig,
  requireRecordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import {
  describedField,
  notModified,
  ordersDescriptor,
  read,
} from './fixtures/descriptor.js';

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
const OVER_TEN: FilterLeaf = {
  field: 'amount',
  operator: FilterOperator.GT,
  value: 10,
};
const search = (value: string): FilterLeaf => ({
  field: 'keyword',
  operator: FilterOperator.SEARCH,
  value,
});
const group = (
  op: FilterTree['op'],
  ...children: FilterNode[]
): FilterTree => ({ op, children });
const EITHER = group('or', PAID, IN_CN);
const EDITED = group('or', PAID, OVER_TEN);
const NOT_PAID = group('nor', PAID);
const NEITHER = group('nor', PAID, IN_CN);
const PAID_ONLY = group('and', PAID);

function definition(): DataViewDefinition {
  return ordersDefinition({
    fields: [
      ...ordersDefinition().fields,
      { name: 'keyword', label: 'Search orders', kind: 'search' },
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
    ],
  });
}

describe('shedsWrapper: by shape and place', () => {
  // [what, before, after, sheds]
  const rows: [string, FilterTree, FilterTree, boolean][] = [
    [
      'an or beside a leaf, the leaf gone',
      group('and', EITHER, PAID),
      group('and', EITHER),
      true,
    ],
    [
      'an or beside a search, the search gone',
      group('and', EITHER, search('x')),
      group('and', EITHER),
      true,
    ],
    [
      'the or edited as the leaf went',
      group('and', EITHER, PAID),
      group('and', EDITED),
      true,
    ],
    [
      'a nor of several beside a leaf',
      group('and', NEITHER, OVER_TEN),
      group('and', NEITHER),
      true,
    ],
    [
      'two ors, one gone',
      group('and', EITHER, EDITED),
      group('and', EDITED),
      true,
    ],
    // Kept: no such group beside a sibling before.
    [
      'a lone wrapper before (saved that way)',
      group('and', EITHER),
      group('and', EITHER),
      false,
    ],
    [
      'built by hand from leaves',
      group('and', PAID, IN_CN),
      group('and', EITHER),
      false,
    ],
    ['a bare or before', EITHER, group('and', EITHER), false],
    [
      'an and group beside a leaf',
      group('and', group('and', PAID, IN_CN), OVER_TEN),
      group('and', group('and', PAID, IN_CN)),
      false,
    ],
    // Kept wrapped: a negation is a simple tree's condition.
    [
      'a negation beside a leaf',
      group('and', NOT_PAID, IN_CN),
      group('and', NOT_PAID),
      false,
    ],
    [
      'an or before, a negation after',
      group('and', EITHER, NOT_PAID),
      group('and', NOT_PAID),
      false,
    ],
    // After holds more, or is no wrapper.
    [
      'a sibling still there',
      group('and', EITHER, PAID, IN_CN),
      group('and', EITHER, PAID),
      false,
    ],
    [
      'a lone leaf after',
      group('and', EITHER, PAID),
      group('and', PAID),
      false,
    ],
    ['an or root after', group('and', EITHER, PAID), EITHER, false],
  ];

  it.each(rows)('%s', (_, before, after, sheds) => {
    expect(shedsWrapper(before, after)).toBe(sheds);
  });
});

describe('lastFirst', () => {
  it('orders paths last in document order first, a node after what it holds', () => {
    expect(lastFirst([[0], [2], [0, 1], [1, 0], [0, 1, 3]])).toEqual([
      [2],
      [1, 0],
      [0, 1, 3],
      [0, 1],
      [0],
    ]);
  });

  it('leaves the paths it was given as they were', () => {
    const paths = [[0], [1]];
    lastFirst(paths);
    expect(paths).toEqual([[0], [1]]);
  });
});

describe('shedOnApply', () => {
  const VIEW = { fields: definition().fields, kinds: builtinFieldKindRegistry };
  const of = (filter: FilterTree) => ({ filter, sort: [] });
  const before = of(group('and', EITHER, PAID));
  const after = of(group('and', EITHER));

  it('sheds in force and in the draft together, the rest kept', () => {
    expect(shedOnApply(before, after, after, null, VIEW)).toEqual({
      inForce: of(EITHER),
      draft: of(EITHER),
    });
  });

  it('sheds a draft that is the group edited', () => {
    expect(
      shedOnApply(before, after, of(group('and', EDITED)), null, VIEW),
    ).toEqual({
      inForce: of(EITHER),
      draft: of(EDITED),
    });
  });

  it('sheds neither while the draft holds a condition beside the group', () => {
    expect(
      shedOnApply(
        before,
        after,
        of(group('and', EITHER, OVER_TEN)),
        null,
        VIEW,
      ),
    ).toBeNull();
  });

  it('keeps a filter put in force that is the saved one', () => {
    expect(shedOnApply(before, after, after, after, VIEW)).toBeNull();
    expect(shedOnApply(before, after, after, of(EITHER), VIEW)).toEqual({
      inForce: of(EITHER),
      draft: of(EITHER),
    });
    // A saved filter that differs only by a blank leaf is the saved one.
    expect(
      shedOnApply(
        before,
        after,
        after,
        of(group('and', EITHER, search(''))),
        VIEW,
      ),
    ).toBeNull();
    // A saved config with no filter of its own keeps nothing.
    expect(
      shedOnApply(before, after, after, { kind: 'dashboard' }, VIEW),
    ).toEqual({
      inForce: of(EITHER),
      draft: of(EITHER),
    });
  });

  it('puts a bare group that is the saved lone wrapper’s back into it', () => {
    const saved = of(group('and', EITHER));
    expect(
      shedOnApply(of(EDITED), of(EITHER), of(EITHER), saved, VIEW),
    ).toEqual({ inForce: saved, draft: saved });
    // Not another group, not a draft holding more, not a negation.
    expect(
      shedOnApply(of(EITHER), of(EDITED), of(EDITED), saved, VIEW),
    ).toBeNull();
    expect(
      shedOnApply(
        of(EDITED),
        of(EITHER),
        of(group('and', EITHER, PAID)),
        saved,
        VIEW,
      ),
    ).toBeNull();
    expect(
      shedOnApply(
        of(PAID_ONLY),
        of(NOT_PAID),
        of(NOT_PAID),
        of(group('and', NOT_PAID)),
        VIEW,
      ),
    ).toBeNull();
  });

  it('counts a blank sibling in before by position, while still keeping a saved config with one (#8081)', () => {
    const withBlank = of(group('and', EITHER, search('')));
    expect(shedOnApply(withBlank, after, after, null, VIEW)).toEqual({
      inForce: of(EITHER),
      draft: of(EITHER),
    });
    expect(shedOnApply(withBlank, after, after, withBlank, VIEW)).toBeNull();
  });

  it('compiles the shed tree as it compiled the wrapped one', () => {
    const context = { now: new Date('2026-09-17T00:00:00Z'), timeZone: 'UTC' };
    const compiled = (tree: FilterTree) =>
      compileFilter(
        definition().fields,
        tree,
        builtinFieldKindRegistry,
        context,
      );
    for (const shed of [EITHER, NEITHER])
      expect(compiled(shed)).toEqual(compiled(group('and', shed)));
  });
});

async function opened(
  filter: FilterTree,
  options: { autoApply?: boolean; filterMode?: 'simple' | 'advanced' } = {},
) {
  const clock = testEnvironment();
  const source = testSource();
  const engine = new ViewEngine({
    resources: resourcesOf([definition()], () => source),
    store: new MemoryViewStore({
      instances: [
        {
          id: 'mine',
          definitionId: 'orders',
          title: 'Mine',
          scope: 'personal',
          revision: '1',
          config: recordConfig({
            filter,
            filterMode: options.filterMode ?? 'advanced',
          }),
        },
      ],
    }),
    environment: clock.environment,
  });
  const runtime = (await engine.open('mine')) as RecordViewRuntime;
  await nextTask();
  if (options.autoApply) runtime.setAutoApply(true);
  return { runtime, clock, source };
}

const waiting = (runtime: RecordViewRuntime) => {
  const { draft, applied, issues } = runtime.getSnapshot();
  return comparePending(draft, applied, issues).count;
};

/** A view saved as an `or`, with a search put in force beside it. */
async function searched() {
  const view = await opened(EITHER);
  const box = renderHook(() => useSearchBox(view.runtime)).result;
  const editor = renderHook(() => useFilterEditor(view.runtime)).result;
  act(() => box.current!.set('late'));
  act(() => box.current!.submit());
  // The applied bar describes what ran: the answer lands before its ✕.
  await act(async () => {
    await nextTask();
  });
  expect(view.runtime.getSnapshot().applied.filter).toEqual(
    group('and', EITHER, search('late')),
  );
  return { ...view, box, editor };
}

function expectOne(
  runtime: RecordViewRuntime,
  filter: FilterTree,
  dirty: boolean,
) {
  const state = runtime.getSnapshot();
  expect(state.applied.filter).toEqual(filter);
  expect(state.draft.filter).toEqual(filter);
  expect(state.dirty).toBe(dirty);
  expect(waiting(runtime)).toBe(0);
}

describe('a search beside a saved or, removed three ways, leaves one tree', () => {
  it('by the search box’s ✕', async () => {
    const { runtime, box } = await searched();
    act(() => box.current!.clear());
    expectOne(runtime, EITHER, false);
  });

  it('by the editor’s pill ✕, then Apply', async () => {
    const { runtime, editor } = await searched();
    act(() => editor.current.remove([1]));
    // Before Apply only the removed condition waits, as on main.
    expect(runtime.getSnapshot().draft.filter).toEqual(group('and', EITHER));
    expect(waiting(runtime)).toBe(1);

    act(() => editor.current.submit());
    expectOne(runtime, EITHER, false);
  });

  it('by the applied bar’s ✕, which takes the search out rather than blanking it', async () => {
    const { runtime, editor, box } = await searched();
    act(() => editor.current.unset([[1]]));
    expectOne(runtime, EITHER, false);
    expect(box.current!.value).toBe('');
    expect(box.current!.applied).toBe('');
  });

  it('by the applied bar’s ✕ on the group and the search at once', async () => {
    const { runtime, editor, box } = await searched();
    act(() => editor.current.unset([[0], [1]]));
    const state = runtime.getSnapshot();
    // The group blanked, the search taken out: the group alone, in both.
    expect(state.applied.filter.op).toBe('or');
    expect(state.draft.filter).toEqual(state.applied.filter);
    expect(box.current!.applied).toBe('');
  });
});

describe('the last condition beside a group, removed and put in force', () => {
  it('sheds by the editor’s ✕ and Apply', async () => {
    const { runtime } = await opened(group('and', EITHER, OVER_TEN));
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    act(() => editor.current.remove([1]));
    act(() => editor.current.submit());
    expectOne(runtime, EITHER, true);
  });

  // A filter never runs on its own (`autoRunMembers`): the question here is
  // only that an apply that sheds leaves nothing for auto-apply to run again.
  it('runs once with auto-apply on, nothing left to run on its own', async () => {
    const { runtime, clock, source } = await opened(
      group('and', EITHER, OVER_TEN),
      { autoApply: true },
    );
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    const runs = vi.mocked(source.paged).mock.calls.length;
    act(() => editor.current.remove([1]));
    act(() => editor.current.submit());
    await nextTask();
    act(() => clock.advance(60_000));
    await nextTask();
    expectOne(runtime, EITHER, true);
    expect(vi.mocked(source.paged).mock.calls.length).toBe(runs + 1);
  });

  it('is one change to a listener: no state shows the two trees apart', async () => {
    const { runtime } = await opened(group('and', EITHER, OVER_TEN));
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    act(() => editor.current.remove([1]));
    const seen: [FilterTree, FilterTree][] = [];
    const stop = runtime.subscribe(() => {
      const { draft, applied } = runtime.getSnapshot();
      seen.push([draft.filter, applied.filter]);
    });
    act(() => editor.current.submit());
    stop();
    expect(runtime.getSnapshot().applied.filter).toEqual(EITHER);
    expect(seen.length).toBeGreaterThan(0);
    for (const [draft, applied] of seen) expect(draft).toEqual(applied);
  });

  it('keeps a negation wrapped', async () => {
    const { runtime } = await opened(group('and', NOT_PAID, IN_CN));
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    act(() => editor.current.remove([1]));
    act(() => editor.current.submit());
    expectOne(runtime, group('and', NOT_PAID), true);
  });

  it('keeps an and built by hand around an or', async () => {
    const { runtime } = await opened(group('and', PAID, IN_CN));
    act(() => runtime.edit({ filter: group('and', EITHER) }));
    act(() => runtime.apply());
    expectOne(runtime, group('and', EITHER), true);
  });

  it('keeps a view saved as an and around an or when reverted to it', async () => {
    const { runtime } = await opened(group('and', EITHER));
    act(() => runtime.edit({ filter: group('and', EITHER, OVER_TEN) }));
    act(() => runtime.apply());
    act(() => runtime.revert());
    expectOne(runtime, group('and', EITHER), false);
  });

  it('keeps both wrapped while the draft holds a condition beside the group', async () => {
    const { runtime } = await opened(group('and', EITHER, OVER_TEN));
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    act(() => editor.current.remove([1]));
    act(() => editor.current.addLeaf('warehouse'));
    act(() => runtime.apply({ filter: group('and', EITHER) }));
    const state = runtime.getSnapshot();
    expect(state.applied.filter).toEqual(group('and', EITHER));
    expect(state.draft.filter.children).toHaveLength(2);
  });
});

describe('a handed condition taken back', () => {
  // The applied bar joins a range on one number field into one badge, whose
  // ✕ hands over both paths: the earlier one taken out first moved the later
  // one, and main left `amount < 50` in force (#7992's reader).
  it('takes a handed range off whole, back to the saved view', async () => {
    const { runtime } = await opened(group('and', IN_CN));
    const from: FilterLeaf = { ...OVER_TEN, operator: FilterOperator.GTE };
    const to: FilterLeaf = {
      ...OVER_TEN,
      operator: FilterOperator.LT,
      value: 50,
    };
    const handed = group('and', from, to);
    const config = requireRecordConfig(runtime.getSnapshot().draft);
    act(() =>
      runtime.edit({ filter: withHandedFilter(config, handed).filter }),
    );
    act(() => runtime.apply());
    await nextTask();
    expect(runtime.getSnapshot().applied.filter).toEqual(
      group('and', IN_CN, from, to),
    );
    const base = renderHook(() => useFilterEditor(runtime)).result;
    const editor = renderHook(() =>
      useHandedRemoval(base.current, {
        handed: {
          kind: 'view',
          definitionId: 'orders',
          instanceId: 'mine',
          scopeFilter: null,
          filter: handed,
        },
        runtime,
      }),
    ).result;

    act(() => editor.current.unset([[1], [2]]));

    expectOne(runtime, group('and', IN_CN), false);
  });

  it('leaves an edit of the group waiting, and without its wrapper', async () => {
    const { runtime } = await opened(EITHER);
    const handed = group('and', OVER_TEN);
    const config = requireRecordConfig(runtime.getSnapshot().draft);
    act(() =>
      runtime.edit({ filter: withHandedFilter(config, handed).filter }),
    );
    act(() => runtime.apply());
    await nextTask();
    expect(runtime.getSnapshot().applied.filter).toEqual(
      group('and', EITHER, OVER_TEN),
    );
    act(() =>
      runtime.edit({ filter: group('and', group('or', PAID), OVER_TEN) }),
    );
    const base = renderHook(() => useFilterEditor(runtime)).result;
    const editor = renderHook(() =>
      useHandedRemoval(base.current, {
        handed: {
          kind: 'view',
          definitionId: 'orders',
          instanceId: 'mine',
          scopeFilter: null,
          filter: handed,
        },
        runtime,
      }),
    ).result;

    act(() => editor.current.unset([[1]]));

    // Only the condition the badge named is out of force (#9916).
    expect(runtime.getSnapshot().applied.filter).toEqual(EITHER);
    expect(waiting(runtime)).toBeGreaterThan(0);
    act(() => runtime.apply());
    expectOne(runtime, group('or', PAID), true);
  });

  it('leaves nothing waiting after an applied edit of the group', async () => {
    const { runtime } = await opened(EITHER);
    const handed = group('and', OVER_TEN);
    const config = requireRecordConfig(runtime.getSnapshot().draft);
    act(() =>
      runtime.edit({ filter: withHandedFilter(config, handed).filter }),
    );
    act(() => runtime.apply());
    await nextTask();
    // The group edited and applied: the saved tree no longer comes back.
    act(() =>
      runtime.edit({ filter: group('and', group('or', PAID), OVER_TEN) }),
    );
    act(() => runtime.apply());
    await nextTask();
    const base = renderHook(() => useFilterEditor(runtime)).result;
    const editor = renderHook(() =>
      useHandedRemoval(base.current, {
        handed: {
          kind: 'view',
          definitionId: 'orders',
          instanceId: 'mine',
          scopeFilter: null,
          filter: handed,
        },
        runtime,
      }),
    ).result;

    act(() => editor.current.unset([[1]]));
    await nextTask();

    const { draft, applied } = runtime.getSnapshot();
    expect(applied.filter).toEqual(group('or', PAID));
    expect(draft.filter).toEqual(applied.filter);
    expect(waiting(runtime)).toBe(0);
  });

  it.each([
    ['unedited', EITHER, group('and', EITHER)],
    ['edited and applied', group('or', PAID), group('and', group('or', PAID))],
  ])(
    'keeps the group wrapped in both trees while a condition waits beside it (%s)',
    async (_how, inForce, kept) => {
      const { runtime } = await opened(EITHER);
      const handed = group('and', OVER_TEN);
      act(() => runtime.edit({ filter: group('and', inForce, OVER_TEN) }));
      act(() => runtime.apply());
      await nextTask();
      act(() =>
        runtime.edit({ filter: group('and', inForce, OVER_TEN, IN_CN) }),
      );
      const base = renderHook(() => useFilterEditor(runtime)).result;
      const editor = renderHook(() =>
        useHandedRemoval(base.current, {
          handed: {
            kind: 'view',
            definitionId: 'orders',
            instanceId: 'mine',
            scopeFilter: null,
            filter: handed,
          },
          runtime,
        }),
      ).result;

      act(() => editor.current.unset([[1]]));
      await nextTask();

      const { draft, applied } = runtime.getSnapshot();
      expect(applied.filter).toEqual(kept);
      expect(draft.filter).toEqual(group('and', inForce, IN_CN));
      expect(waiting(runtime)).toBe(1);
    },
  );

  /** `runtime` with the handed ✕ of `handed` over its editor. */
  const handedEditor = (runtime: RecordViewRuntime, handed: FilterTree) => {
    const base = renderHook(() => useFilterEditor(runtime)).result;
    return renderHook(() =>
      useHandedRemoval(base.current, {
        handed: {
          kind: 'view',
          definitionId: 'orders',
          instanceId: 'mine',
          scopeFilter: null,
          filter: handed,
        },
        runtime,
      }),
    ).result;
  };

  it('keeps a saved negation wrapped in both trees while a condition waits', async () => {
    const { runtime } = await opened(NEITHER);
    act(() => runtime.edit({ filter: group('and', NEITHER, OVER_TEN) }));
    act(() => runtime.apply());
    await nextTask();
    act(() => runtime.edit({ filter: group('and', NEITHER, OVER_TEN, IN_CN) }));
    const editor = handedEditor(runtime, group('and', OVER_TEN));
    act(() => editor.current.unset([[1]]));
    await nextTask();
    expect(runtime.getSnapshot().applied.filter).toEqual(group('and', NEITHER));
    expect(runtime.getSnapshot().draft.filter).toEqual(
      group('and', NEITHER, IN_CN),
    );
    expect(waiting(runtime)).toBe(1);
  });

  it('leaves a removal still waiting as the one change, the group wrapped in both', async () => {
    const { runtime } = await opened(EITHER);
    act(() => runtime.edit({ filter: group('and', EITHER, PAID, OVER_TEN) }));
    act(() => runtime.apply());
    await nextTask();
    // `paid` taken out in the editor, not applied.
    act(() => runtime.edit({ filter: group('and', EITHER, OVER_TEN) }));
    const editor = handedEditor(runtime, group('and', OVER_TEN));
    act(() => editor.current.unset([[2]]));
    await nextTask();
    expect(runtime.getSnapshot().applied.filter).toEqual(
      group('and', EITHER, PAID),
    );
    expect(runtime.getSnapshot().draft.filter).toEqual(group('and', EITHER));
    expect(waiting(runtime)).toBe(1);
  });

  it('gives a view saved in the simple editor back clean after its pill ✕ and an apply', async () => {
    const { runtime } = await opened(EITHER, { filterMode: 'simple' });
    const config = requireRecordConfig(runtime.getSnapshot().draft);
    act(() =>
      runtime.edit({
        ...withHandedFilter(config, group('and', OVER_TEN)),
        filterMode: 'advanced',
      }),
    );
    act(() => runtime.apply());
    await nextTask();
    const editor = handedEditor(runtime, group('and', OVER_TEN));
    // In the editor, not on the bar: the draft alone, then applied.
    act(() => editor.current.clearValue([1]));
    act(() => runtime.apply());
    await nextTask();
    expect(runtime.getSnapshot().draft.filterMode).toBe('simple');
    expectOne(runtime, EITHER, false);
  });

  it('finds the condition of its badge while the rows on screen are older', async () => {
    const { runtime } = await opened(group('and', IN_CN));
    const handed = group('and', PAID, OVER_TEN);
    const config = requireRecordConfig(runtime.getSnapshot().draft);
    act(() =>
      runtime.edit({ filter: withHandedFilter(config, handed).filter }),
    );
    act(() => runtime.apply());
    await nextTask();
    // Taken out and applied, its answer still on the way: the badges are the
    // older rows', and `amount` is at another place in force by now.
    act(() => runtime.edit({ filter: group('and', IN_CN, OVER_TEN) }));
    act(() => runtime.apply());
    const base = renderHook(() => useFilterEditor(runtime)).result;
    const editor = renderHook(() =>
      useHandedRemoval(base.current, {
        handed: {
          kind: 'view',
          definitionId: 'orders',
          instanceId: 'mine',
          scopeFilter: null,
          filter: handed,
        },
        runtime,
      }),
    ).result;

    // `paid` is in force no longer: nothing to take off, and nothing runs.
    const applies = vi.spyOn(runtime, 'apply');
    act(() => editor.current.unset([[1]]));
    expect(applies).not.toHaveBeenCalled();
    expect(runtime.getSnapshot().applied.filter).toEqual(
      group('and', IN_CN, OVER_TEN),
    );
    act(() => editor.current.unset([[2]]));
    expectOne(runtime, group('and', IN_CN), false);
  });
  it('takes a search and a handed condition off in one ✕, the later path first', async () => {
    const { runtime } = await opened(EITHER);
    const handed = group('and', OVER_TEN);
    act(() =>
      runtime.edit({ filter: group('and', EITHER, search('late'), OVER_TEN) }),
    );
    act(() => runtime.apply());
    await nextTask();
    const base = renderHook(() => useFilterEditor(runtime)).result;
    const editor = renderHook(() =>
      useHandedRemoval(base.current, {
        handed: {
          kind: 'view',
          definitionId: 'orders',
          instanceId: 'mine',
          scopeFilter: null,
          filter: handed,
        },
        runtime,
      }),
    ).result;

    act(() => editor.current.unset([[1], [2]]));

    expectOne(runtime, EITHER, false);
  });

  /** A view saved with `saved`, once it ran with what a board handed it. */
  const landed = async (saved: FilterTree, handed: FilterTree) => {
    const { runtime } = await opened(saved, {
      filterMode: isSimpleTree(saved) ? 'simple' : 'advanced',
    });
    const { filter, filterMode } = withHandedFilter(
      requireRecordConfig(runtime.getSnapshot().draft),
      handed,
    );
    act(() => runtime.edit({ filter, filterMode }));
    act(() => runtime.apply());
    await act(async () => nextTask());
    /** The ✕ of the badge at `path`, and what is in force after its answer. */
    const press = async (path: FilterPath) => {
      const editor = handedEditor(runtime, handed);
      act(() => editor.current.unset([path]));
      await act(async () => nextTask());
      const { applied, draft } = runtime.getSnapshot();
      expect(draft.filter).toEqual(applied.filter);
      return applied.filter;
    };
    return { runtime, press };
  };
  const status = (...value: string[]): FilterLeaf => ({
    field: 'status',
    operator: FilterOperator.IN,
    value,
  });
  const amount = (operator: FilterOperator, value: number): FilterLeaf => ({
    field: 'amount',
    operator,
    value,
  });
  const created = (value: FilterLeaf['value']): FilterLeaf => ({
    field: 'createdAt',
    operator: FilterOperator.BETWEEN,
    value,
  });
  const days = (from: string, to: string) =>
    created({
      type: 'absolute',
      from: `${from}T00:00:00+08:00`,
      to: `${to}T23:59:59.999+08:00`,
    });
  const YEAR = days('2025-01-01', '2025-12-31');
  const NOVEMBER = days('2025-11-01', '2025-11-30');
  const SINGLES = days('2025-11-11', '2025-11-11');
  const RECENT = created({
    type: 'relative',
    amount: 30,
    unit: 'day',
    direction: 'past',
  });
  const and = (...children: FilterNode[]) => group('and', ...children);
  const HOSTS = group('or', IN_CN, OVER_TEN);

  // #10626. Each step is the ✕ of one badge and what it leaves in force: a
  // handed condition goes whole, with the "all of" the join put it in, and
  // what of the view's own gave it its place comes back.
  it.each<[string, FilterTree, FilterTree, [FilterPath, FilterTree][]]>([
    [
      'one beside the view’s own on its field',
      and(status('PAID', 'NEW'), IN_CN),
      and(status('PAID')),
      [[[2], and(status('PAID', 'NEW'), IN_CN)]],
    ],
    [
      'one that says the very condition the view was saved with',
      and(status('PAID')),
      and(status('PAID')),
      [[[1], and(status('PAID'))]],
    ],
    [
      'two bounds that are the ones the view was saved with',
      and(amount(FilterOperator.GTE, 100), amount(FilterOperator.LT, 200)),
      and(amount(FilterOperator.GTE, 100), amount(FilterOperator.LT, 200)),
      [
        [
          [2],
          and(amount(FilterOperator.GTE, 100), amount(FilterOperator.LT, 200)),
        ],
      ],
    ],
    [
      'a stretch of time in the place of a wider one',
      and(YEAR, IN_CN),
      and(NOVEMBER),
      [[[0], and(YEAR, IN_CN)]],
    ],
    [
      'a stretch in the place of a wider one, then the day beside it',
      and(YEAR),
      and(NOVEMBER, SINGLES),
      [
        [[0], and(YEAR, and(SINGLES))],
        [[1], and(YEAR)],
      ],
    ],
    [
      'the day beside a stretch, then the stretch',
      and(YEAR),
      and(NOVEMBER, SINGLES),
      [
        [[1], and(NOVEMBER)],
        [[0], and(YEAR)],
      ],
    ],
    [
      'two filters on one field and the group pressed on it, the first first',
      and(IN_CN),
      and(YEAR, and(RECENT), NOVEMBER),
      [
        [[1], and(IN_CN, and(RECENT), and(NOVEMBER))],
        [[1], and(IN_CN, and(NOVEMBER))],
        [[1], and(IN_CN)],
      ],
    ],
    [
      'two filters on one field and the group pressed on it, the last first',
      and(IN_CN),
      and(YEAR, and(RECENT), NOVEMBER),
      [
        [[3], and(IN_CN, YEAR, and(RECENT))],
        [[2], and(IN_CN, YEAR)],
        [[1], and(IN_CN)],
      ],
    ],
    [
      'two bounds beside one of the view’s own',
      and(amount(FilterOperator.GTE, 50)),
      and(amount(FilterOperator.GTE, 100), amount(FilterOperator.LT, 200)),
      [[[1], and(amount(FilterOperator.GTE, 50))]],
    ],
    [
      'an "any of" a host built, left alone at the root',
      and(),
      and(PAID, HOSTS),
      [
        [[0], HOSTS],
        [[], and()],
      ],
    ],
  ])('takes off whole %s', async (_what, saved, handed, steps) => {
    const { runtime, press } = await landed(saved, handed);
    for (const [path, left] of steps) expect(await press(path)).toEqual(left);
    expectOne(runtime, saved, false);
  });

  it.each<[string, FilterTree, FilterTree, FilterPath[], FilterTree]>([
    [
      'with one handed beside it',
      and(status('PAID', 'NEW')),
      and(status('PAID')),
      [[0]],
      and(status(), and(status('PAID'))),
    ],
    [
      'in a group of its own, that says what one handed did',
      and(EITHER, and(PAID)),
      and(PAID),
      [[1], [1]],
      and(EITHER, and({ ...PAID, value: '' })),
    ],
    [
      'that is an "any of", as one handed was',
      EITHER,
      and(EITHER),
      [[1], []],
      group('or', { ...PAID, value: '' }, { ...IN_CN, value: '' }),
    ],
  ])(
    'clears a condition of the view’s own as ever, %s',
    async (_how, saved, handed, paths, left) => {
      const { runtime, press } = await landed(saved, handed);
      for (const path of paths) await press(path);
      expect(runtime.getSnapshot().draft.filter).toEqual(left);
    },
  );

  it('leaves the view’s own "any of" where a ✕ is pressed twice before the answer', async () => {
    const { runtime } = await landed(EITHER, and(EITHER));
    const editor = handedEditor(runtime, and(EITHER));
    act(() => editor.current.unset([[1]]));
    act(() => editor.current.unset([[1]]));
    expectOne(runtime, EITHER, false);
  });
});

describe('the unavailable fix', () => {
  it('sheds the wrapper the condition it took out leaves, once applied', async () => {
    const base = ordersDescriptor();
    const narrow: QueryModelDescriptor = {
      ...base,
      version: 'sha256:orders-narrow',
      fields: base.fields.map(field =>
        field.path === 'status'
          ? describedField('status', { filter: { operators: [] } })
          : field,
      ),
    };
    const describe = vi.fn();
    describe.mockResolvedValueOnce(read(narrow));
    describe.mockImplementation((version?: string) =>
      Promise.resolve(notModified(version ?? '')),
    );
    const either = group('or', IN_CN, OVER_TEN);
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () =>
        testSource({ describe }),
      ),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'mine',
            definitionId: 'orders',
            title: 'Mine',
            scope: 'personal',
            revision: '1',
            config: recordConfig({
              filter: group('and', either, PAID),
              filterMode: 'advanced',
            }),
          },
        ],
      }),
      environment: testEnvironment().environment,
    });
    const runtime = (await engine.open('mine')) as ViewRuntime<DataViewConfig>;
    await nextTask();
    expect(runtime.unavailable()).not.toEqual([]);

    act(() => runtime.removeUnavailable());
    expect(runtime.getSnapshot().draft.filter).toEqual(group('and', either));
    act(() => runtime.apply());

    const state = runtime.getSnapshot();
    expect(state.applied.filter).toEqual(either);
    expect(state.draft.filter).toEqual(either);
  });
});

describe('the lone group is told by its shape and place, not by which it is', () => {
  // The old group and its sibling gone and another group put there, in one
  // Apply: shed, as for the old group edited. Kept would match the same
  // records one level deeper; shed is the shape the editor's own removal
  // gives, and the rule reads no identity a tree does not carry.
  it('sheds another group put in the place of the old group and its sibling', async () => {
    const { runtime } = await opened(group('and', EITHER, OVER_TEN));
    act(() => runtime.edit({ filter: group('and', NEITHER) }));
    act(() => runtime.apply());
    expectOne(runtime, NEITHER, true);
  });
});

describe('a view saved as an and around an or, put back by hand', () => {
  // A removal shed the wrapper; the group edited back to the saved one goes
  // back into the saved wrapper, so the view is clean as on main.
  it('takes the saved wrapper again, clean', async () => {
    const { runtime } = await opened(group('and', EITHER));
    act(() => runtime.edit({ filter: group('and', EITHER, OVER_TEN) }));
    act(() => runtime.apply());
    act(() => runtime.edit({ filter: group('and', EDITED) }));
    act(() => runtime.apply());
    expectOne(runtime, EDITED, true);

    act(() => runtime.edit({ filter: EITHER }));
    act(() => runtime.apply());
    expectOne(runtime, group('and', EITHER), false);
  });

  it('leaves both bare while the draft holds more than the group', async () => {
    const { runtime } = await opened(group('and', EITHER));
    act(() => runtime.edit({ filter: group('and', EITHER, OVER_TEN) }));
    act(() => runtime.apply());
    act(() => runtime.edit({ filter: group('and', EDITED) }));
    act(() => runtime.apply());
    act(() => runtime.edit({ filter: group('and', EITHER, PAID) }));
    act(() => runtime.apply({ filter: EITHER }));
    const state = runtime.getSnapshot();
    expect(state.applied.filter).toEqual(EITHER);
    expect(state.draft.filter).toEqual(group('and', EITHER, PAID));
  });
});

describe('a config saved by main with a blank root search beside an or', () => {
  const saved = group('and', EITHER, search(''));

  it('opens clean, and keeps its and when the blank search goes by the pill ✕', async () => {
    const { runtime } = await opened(saved);
    expect(runtime.getSnapshot().dirty).toBe(false);
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    act(() => editor.current.remove([1]));
    act(() => editor.current.submit());
    expectOne(runtime, group('and', EITHER), false);
  });

  it('keeps its and, clean, when a search typed there is cleared', async () => {
    const { runtime } = await opened(saved);
    const box = renderHook(() => useSearchBox(runtime)).result;
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    act(() => box.current!.set('late'));
    act(() => box.current!.submit());
    // The applied bar describes what ran: the answer lands before its ✕.
    await act(async () => {
      await nextTask();
    });
    act(() => editor.current.unset([[1]]));
    expectOne(runtime, group('and', EITHER), false);

    act(() => box.current!.set('late'));
    act(() => box.current!.submit());
    act(() => box.current!.clear());
    expectOne(runtime, group('and', EITHER), false);
  });
});

describe('removing a condition in two steps (#8081)', () => {
  it('sheds the wrapper and stays clean when the applied bar ✕ blanks a row before the editor removes it', async () => {
    const { runtime } = await opened(EITHER);
    act(() => runtime.edit({ filter: group('and', EITHER, PAID) }));
    act(() => runtime.apply());
    // The applied bar describes what ran: the answer lands before its ✕.
    await act(async () => {
      await nextTask();
    });
    const editor = renderHook(() => useFilterEditor(runtime)).result;
    // Step 1: the applied bar's ✕ blanks the leaf and keeps its row in force.
    act(() => editor.current.unset([[1]]));
    // Step 2: the reader removes the blank row in the editor and applies.
    act(() => editor.current.remove([1]));
    act(() => editor.current.submit());
    expectOne(runtime, EITHER, false);
    // Both shapes compile to the same filter and match the same records.
    const context = {
      now: testEnvironment().environment.now(),
      timeZone: 'UTC',
    };
    expect(
      compileFilter(
        definition().fields,
        EITHER,
        builtinFieldKindRegistry,
        context,
      ),
    ).toEqual(
      compileFilter(
        definition().fields,
        group('and', EITHER),
        builtinFieldKindRegistry,
        context,
      ),
    );
  });
});
