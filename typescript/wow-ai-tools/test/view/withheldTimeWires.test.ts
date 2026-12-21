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
 * The wires a board's time filter gets on its own (derived from each panel's
 * view) are moved by a tool's edit as the engine moves them: an edit that
 * leaves the value of a time filter on shown fields alone is refused.
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import type {
  DashboardViewConfig,
  DataViewDefinition,
  FilterNode,
} from '@ahoo-wang/wow-view-engine';
import { recordConfig } from '../fixtures.js';
import { openBoard, orders } from './withheldOrdersFixture.js';

const pii = { level: 'pii', comparable: true } as const;
const DAY = {
  type: 'absolute',
  from: '1987-03-04T00:00:00.000Z',
  to: '1987-03-04T23:59:59.999Z',
};
const when = { name: 'when', label: 'When', kind: 'datetime', default: DAY };
const label = { name: 'label', label: 'Label', kind: 'string' };

/**
 * Orders that happen at a withheld birthday; the system view `recent` says
 * they happen when they were made, `whole` is read whole, and `mine` is timed
 * as its definition is.
 */
function timed(): DataViewDefinition {
  const base = orders({});
  return {
    ...base,
    timeField: 'born',
    fields: [
      ...base.fields,
      { name: 'createdAt', label: 'Created', kind: 'datetime' },
      { name: 'born', label: 'Born', kind: 'datetime', sensitivity: pii },
    ],
    views: [
      ...(base.views ?? []),
      {
        id: 'recent',
        title: 'Recent',
        timeField: 'createdAt',
        config: recordConfig(),
      },
      { id: 'whole', title: 'Whole', timeField: null, config: recordConfig() },
      { id: 'mine', title: 'Mine', config: recordConfig() },
    ],
  } as DataViewDefinition;
}

const panel = (id: string, wires: Record<string, string> = {}) => ({
  id,
  kind: 'view',
  instanceId: 'system:orders:all',
  bindings: Object.entries(wires).map(([panelField, dashboardField]) => ({
    dashboardField,
    panelField,
  })),
  layout: { x: 0, y: Number(id.slice(1)) * 4, w: 6, h: 4 },
});

/** p1 reaches `when` on its own at the birthday; p2 is wired by hand to when an order was made. */
const board = (fields: unknown[] = [when, label]) =>
  ({
    fields,
    fixed: { op: 'and', children: [] as FilterNode[] },
    panels: [panel('p1'), panel('p2', { createdAt: 'when' })],
  }) as unknown as Partial<DashboardViewConfig>;

async function opened(fields?: unknown[]) {
  const it = await openBoard(board(fields), timed());
  const derived = it.runtime
    .getSnapshot()
    .draft.panels.find(each => each.id === 'p1');
  expect(derived).toMatchObject({
    bindings: [{ dashboardField: 'when', panelField: 'born', derived: true }],
  });
  return it;
}

const filter = (filterSpec: ToolJsonObject): ToolJsonObject => ({
  action: 'manage_filter',
  filterSpec,
});

describe('an edit of a tool that moves a wire the time filter has on its own', () => {
  it.each<[string, ToolJsonObject]>([
    ['a second date filter is added', filter({ op: 'add', type: 'date' })],
    [
      'another filter is made one of dates',
      filter({ op: 'retype', name: 'label', type: 'date' }),
    ],
    [
      'the panel is given a view whose records happen at a shown time',
      {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { instanceId: 'system:orders:recent' },
      },
    ],
    [
      'the panel is given a view read whole',
      {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { instanceId: 'system:orders:whole' },
      },
    ],
  ])('is refused when %s', async (_, args) => {
    const { runtime, call } = await opened();
    const before = runtime.getSnapshot().draft;
    expect(JSON.stringify(await call('view_inspect'))).not.toContain('1987');
    expect(await call('dashboard_control', args)).toMatchObject({
      ok: false,
      code: 'forbidden',
    });
    expect(runtime.getSnapshot().draft).toBe(before);
    expect(JSON.stringify(await call('view_inspect'))).not.toContain('1987');
  });

  it('goes through when the new view happens at a withheld time too', async () => {
    const { runtime, call } = await opened();
    expect(
      await call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { instanceId: 'system:orders:mine' },
      }),
    ).toMatchObject({ ok: true });
    expect(
      await call('dashboard_control', filter({ op: 'add', type: 'text' })),
    ).toMatchObject({ ok: true });
    expect(runtime.getSnapshot().draft.fields).toHaveLength(3);
    expect(JSON.stringify(await call('view_inspect'))).not.toContain('1987');
  });

  it('is judged with the wire the engine takes off where the filter is unwired by hand', async () => {
    const { runtime, call } = await openBoard(
      {
        ...board(),
        panels: [
          panel('p1', { born: 'when' }),
          panel('p2', { createdAt: 'when' }),
        ],
      } as Partial<DashboardViewConfig>,
      timed(),
    );
    expect(
      await call(
        'dashboard_control',
        filter({ op: 'unbind', name: 'when', panelId: 'p1' }),
      ),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(
      runtime.getSnapshot().draft.panels.find(each => each.id === 'p1'),
    ).toMatchObject({ bindings: [{ panelField: 'born' }] });
  });
});

describe('the time filter on a panel whose view the engine has not opened', () => {
  it('is not taken to reach a view the definition does not declare', async () => {
    const { call } = await openBoard(
      {
        ...board(),
        panels: [
          { ...panel('p1'), instanceId: 'system:orders:gone' },
          panel('p2', { born: 'when' }),
          panel('p3', { createdAt: 'when' }),
        ],
      } as Partial<DashboardViewConfig>,
      timed(),
    );
    expect(JSON.stringify(await call('view_inspect'))).not.toContain('1987');
    expect(
      await call(
        'dashboard_control',
        filter({ op: 'unbind', name: 'when', panelId: 'p2' }),
      ),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(JSON.stringify(await call('view_inspect'))).not.toContain('1987');
  });

  it.each(['system:orders:all:x', 'system:orders:mine:'])(
    'is not taken to reach a view under the malformed id %s',
    async instanceId => {
      const { runtime, call } = await opened();
      expect(
        await call('dashboard_control', {
          action: 'update_panel',
          panelId: 'p1',
          panelSpec: { instanceId },
        }),
      ).toMatchObject({ ok: false, code: 'forbidden' });
      runtime.apply();
      expect(JSON.stringify(await call('view_inspect'))).not.toContain('1987');
    },
  );

  it('is withheld until the view a panel is given is read', async () => {
    const { call } = await opened();
    const [edit, seen] = await Promise.all([
      call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { instanceId: 'system:orders:mine' },
      }),
      call('view_inspect'),
    ]);
    expect(edit).toMatchObject({ ok: true });
    expect(JSON.stringify(seen)).not.toContain('1987');
    expect(JSON.stringify(await call('view_inspect'))).not.toContain('1987');
  });
});
