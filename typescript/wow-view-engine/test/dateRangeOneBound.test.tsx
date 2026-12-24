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

import { useEffect } from 'react';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { act, cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  MemoryViewStore,
  ViewEngine,
  type FilterLeaf,
  type FilterOperatorName,
  type FilterTree,
  type ViewInstance,
} from '../src/index.js';
import {
  compileFilter,
  describeFilter,
  sameFilterNode,
  type AbsoluteDateTimeValue,
} from '../src/filter/index.js';
import { useFilterEditor } from '../src/react/index.js';
import {
  FilterPanel,
  useSurfaceDisplay,
  useViewMessages,
  ViewSurface,
} from '../src/ui/index.js';
import { summaryText } from '../src/ui/kit/summary.js';
import {
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

const PAID_DATE_DEF = () =>
  ordersDefinition({
    fields: [
      ...ordersDefinition().fields,
      { name: 'paid', label: 'Paid', kind: 'date' as const },
      { name: 'paidAt', label: 'Paid at', kind: 'datetime' as const },
    ],
  });

async function mountFilter(
  leaf: FilterLeaf,
  options: { timeZone?: string } = {},
) {
  const timeZone = options.timeZone ?? 'UTC';
  const def = PAID_DATE_DEF();
  const initialConfig = recordConfig({
    filter: { op: 'and', children: [leaf] },
  });
  const saved: ViewInstance = {
    id: 'v-paid',
    definitionId: def.id,
    title: 'Paid orders',
    scope: 'personal',
    revision: '0',
    config: initialConfig,
  };
  const store = new MemoryViewStore({ instances: [saved] });
  const engine = new ViewEngine({
    resources: resourcesOf([def], () => testSource()),
    store,
  });
  const runtime = await engine.open(saved.id);
  const latest: {
    filter: ReturnType<typeof useFilterEditor> | null;
    applied: string;
  } = { filter: null, applied: '' };

  function Probe() {
    const filter = useFilterEditor(runtime);
    const messages = useViewMessages();
    const display = useSurfaceDisplay();
    const applied = describeFilter(
      def.fields,
      filter.tree,
      builtinFieldKindRegistry,
    )
      .map(item => summaryText(item, messages, display))
      .join(' · ');
    useEffect(() => {
      latest.filter = filter;
      latest.applied = applied;
    }, [applied, filter]);
    return <FilterPanel filter={filter} />;
  }

  render(
    <ViewSurface engine={engine} timeZone={timeZone}>
      <Probe />
    </ViewSurface>,
  );

  const currentLeaf = () => latest.filter!.tree.children[0] as FilterLeaf;

  const compiled = () =>
    compileFilter(
      def.fields,
      latest.filter!.tree as FilterTree,
      builtinFieldKindRegistry,
      { now: new Date('2026-09-15T00:00:00Z'), timeZone },
    );

  return {
    user: userEvent.setup(),
    engine,
    runtime,
    filter: () => latest.filter!,
    leaf: currentLeaf,
    value: () => currentLeaf().value as unknown as AbsoluteDateTimeValue,
    applied: () => latest.applied,
    compiled,
    async pickOperator(fieldLabel: string, optionName: string) {
      const user = userEvent.setup();
      await user.click(
        screen.getByRole('combobox', { name: `${fieldLabel} operator` }),
      );
      await user.click(await screen.findByRole('option', { name: optionName }));
    },
    trigger(fieldLabel: string) {
      return screen.getByRole('button', {
        name: new RegExp(`^${fieldLabel} value:`),
      });
    },
  };
}

function absoluteLeaf(
  field: 'paid' | 'paidAt',
  operator: FilterOperatorName,
  value: AbsoluteDateTimeValue,
): FilterLeaf {
  return {
    field,
    operator,
    value: value as unknown as FilterLeaf['value'],
  };
}

describe('date range single-bound transitions and omitted bounds (#10842)', () => {
  it('keeps the upper bound when changed from between to at most, and edits it without leaving to behind', async () => {
    const h = await mountFilter(
      absoluteLeaf('paid', FilterOperator.BETWEEN, {
        type: 'absolute',
        from: '2026-09-01',
        to: '2026-09-30',
      }),
    );

    await h.pickOperator('Paid', 'at most');

    expect(h.trigger('Paid').textContent).toBe('Sep 30, 2026');
    expect(h.applied()).toBe('Paid at most Sep 30, 2026');
    expect(h.value()).toEqual({ type: 'absolute', from: '2026-09-30' });
    expect('to' in h.value()).toBe(false);
    expect(h.compiled()).toMatchObject({
      field: 'paid',
      op: FilterOperator.LTE,
      value: Date.parse('2026-09-30T23:59:59.999Z'),
    });

    await h.user.click(h.trigger('Paid'));
    await h.user.click(
      await screen.findByRole('button', { name: /September 10,/ }),
    );

    expect(h.trigger('Paid').textContent).toBe('Sep 10, 2026');
    expect(h.applied()).toBe('Paid at most Sep 10, 2026');
    expect(h.value()).toEqual({ type: 'absolute', from: '2026-09-10' });
    expect('to' in h.value()).toBe(false);
    expect(h.compiled()).toMatchObject({
      field: 'paid',
      op: FilterOperator.LTE,
      value: Date.parse('2026-09-10T23:59:59.999Z'),
    });
  });

  it('drops the former end when changed from between to at least, allowing a day after it without error', async () => {
    const h = await mountFilter(
      absoluteLeaf('paid', FilterOperator.BETWEEN, {
        type: 'absolute',
        from: '2026-09-01',
        to: '2026-09-30',
      }),
    );

    await h.pickOperator('Paid', 'at least');

    expect(h.trigger('Paid').textContent).toBe('Sep 1, 2026');
    expect(h.value()).toEqual({ type: 'absolute', from: '2026-09-01' });
    expect('to' in h.value()).toBe(false);

    await h.user.click(h.trigger('Paid'));
    await h.user.click(
      await screen.findByRole('button', { name: /Go to the Next Month/i }),
    );
    await h.user.click(
      await screen.findByRole('button', { name: /October 5,/ }),
    );

    expect(h.trigger('Paid').textContent).toBe('Oct 5, 2026');
    expect(h.value()).toEqual({ type: 'absolute', from: '2026-10-05' });
    expect('to' in h.value()).toBe(false);
    expect(h.filter().issues).toEqual([]);
    expect(screen.queryByText(/starts after it ends/i)).toBeNull();
    expect(h.compiled()).toMatchObject({
      field: 'paid',
      op: FilterOperator.GTE,
      value: Date.parse('2026-10-05T00:00:00.000Z'),
    });
  });

  it('does not leave a stale instant end beside an edited wall clock when switching between -> at least -> between', async () => {
    const h = await mountFilter(
      absoluteLeaf('paidAt', FilterOperator.BETWEEN, {
        type: 'absolute',
        from: '2026-09-02T00:00:00.000Z',
        to: '2026-09-10T03:59:59.999Z',
      }),
    );

    await h.pickOperator('Paid at', 'at least');
    expect(h.value()).toEqual({
      type: 'absolute',
      from: '2026-09-02T00:00:00.000Z',
    });
    expect('to' in h.value()).toBe(false);

    await h.user.click(h.trigger('Paid at'));
    const hour = await screen.findByRole('textbox', { name: 'Time hour' });
    await h.user.clear(hour);
    await h.user.type(hour, '09');
    expect(h.value()).toEqual({
      type: 'absolute',
      from: '2026-09-02T09:00',
    });
    expect('to' in h.value()).toBe(false);

    await h.user.keyboard('{Escape}');
    await h.pickOperator('Paid at', 'between');
    expect(h.value()).toEqual({
      type: 'absolute',
      from: '2026-09-02T09:00',
    });
    expect('to' in h.value()).toBe(false);
  });

  it('shows a stored LTE holding both ends by its to and drops to when edited', async () => {
    const h = await mountFilter(
      absoluteLeaf('paid', FilterOperator.LTE, {
        type: 'absolute',
        from: '2026-09-01',
        to: '2026-09-30',
      }),
    );

    expect(h.trigger('Paid').textContent).toBe('Sep 30, 2026');
    expect(h.applied()).toBe('Paid at most Sep 30, 2026');

    await h.user.click(h.trigger('Paid'));
    await h.user.click(
      await screen.findByRole('button', { name: /September 10,/ }),
    );

    expect(h.trigger('Paid').textContent).toBe('Sep 10, 2026');
    expect(h.value()).toEqual({ type: 'absolute', from: '2026-09-10' });
    expect('to' in h.value()).toBe(false);
    expect(h.compiled()).toMatchObject({
      field: 'paid',
      op: FilterOperator.LTE,
      value: Date.parse('2026-09-10T23:59:59.999Z'),
    });
  });

  it('does not open time boxes on a stored whole-day GTE that carries a timed to, and drops to on edit', async () => {
    const h = await mountFilter(
      absoluteLeaf('paidAt', FilterOperator.GTE, {
        type: 'absolute',
        from: '2026-09-01',
        to: '2026-09-30T15:59:59.999Z',
      }),
    );

    expect(h.trigger('Paid at').textContent).toBe('Sep 1, 2026');
    await h.user.click(h.trigger('Paid at'));
    expect(screen.queryByRole('textbox', { name: 'Time hour' })).toBeNull();

    await h.user.click(
      await screen.findByRole('button', { name: /September 5,/ }),
    );
    expect(h.value()).toEqual({ type: 'absolute', from: '2026-09-05' });
    expect('to' in h.value()).toBe(false);
  });

  it('leaves to omitted (not undefined) when editing a single bound or an open-ended range so saving clears dirty', async () => {
    // 1. Saved "at least 1 September" edited to 2 September and saved.
    const single = await mountFilter(
      absoluteLeaf('paid', FilterOperator.GTE, {
        type: 'absolute',
        from: '2026-09-01',
      }),
    );
    await single.user.click(single.trigger('Paid'));
    await single.user.click(
      await screen.findByRole('button', { name: /September 2,/ }),
    );
    expect('to' in single.value()).toBe(false);
    expect(
      sameFilterNode(
        single.leaf(),
        JSON.parse(JSON.stringify(single.leaf())) as FilterLeaf,
      ),
    ).toBe(true);
    await act(async () => {
      await single.engine.save(single.runtime);
    });
    expect(single.runtime.getSnapshot().dirty).toBe(false);
    cleanup();

    // 2. Saved open-ended range ("between" with no `to`) edited on its start and saved.
    const openRange = await mountFilter(
      absoluteLeaf('paidAt', FilterOperator.BETWEEN, {
        type: 'absolute',
        from: '2026-09-01T08:00',
      }),
    );
    await openRange.user.click(openRange.trigger('Paid at'));
    const hour = await screen.findByRole('textbox', { name: 'From time hour' });
    await openRange.user.clear(hour);
    await openRange.user.type(hour, '09');
    expect(openRange.value()).toEqual({
      type: 'absolute',
      from: '2026-09-01T09:00',
    });
    expect('to' in openRange.value()).toBe(false);
    expect(
      sameFilterNode(
        openRange.leaf(),
        JSON.parse(JSON.stringify(openRange.leaf())) as FilterLeaf,
      ),
    ).toBe(true);
    await act(async () => {
      await openRange.engine.save(openRange.runtime);
    });
    expect(openRange.runtime.getSnapshot().dirty).toBe(false);
  });
});
