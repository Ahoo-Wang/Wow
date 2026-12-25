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
 * A panel whose own view holds a withheld condition, on a board whose
 * filters hold nothing withheld: what the tools say of it.
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import type {
  DashboardViewConfig,
  FilterNode,
  RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';
import { is, openBoard, orders, PHONE } from './withheldOrdersFixture.js';

const pii = { level: 'pii', comparable: true } as const;
/** Orders whose system view `calls` reads the calls to one withheld number. */
const definition = () => {
  const base = orders({ sensitivity: pii });
  return orders(
    { sensitivity: pii },
    {
      views: [
        ...(base.views ?? []),
        {
          id: 'calls',
          title: 'Calls',
          config: recordConfig({ filter: is('contact', PHONE) } as never),
        },
      ],
    },
  );
};
const at = (id: string) => ({ x: 0, y: Number(id.slice(1)) * 4, w: 6, h: 4 });
/** An analysis the board owns, narrowed to the withheld number. */
const owned = (id: string, more: object = {}) => ({
  id,
  kind: 'view',
  owned: {
    definitionId: 'orders',
    config: analysisConfig({ filter: is('contact', PHONE) } as never),
  },
  bindings: [],
  layout: at(id),
  ...more,
});
const calls = (id: string, more: object = {}) => ({
  id,
  kind: 'view',
  instanceId: 'system:orders:calls',
  bindings: [],
  layout: at(id),
  ...more,
});
const board = (panels: unknown[], more: object = {}) =>
  ({
    fields: [],
    fixed: { op: 'and', children: [] as FilterNode[] },
    panels,
    ...more,
  }) as unknown as Partial<DashboardViewConfig>;

describe('a panel whose own view holds a withheld condition', () => {
  it('hands on no failure of a source that repeats its query', async () => {
    const { runtime, call } = await openBoard(
      board([owned('p1'), calls('p2')]),
      definition(),
    );
    runtime.apply();
    for (const id of ['p1', 'p2']) {
      await expect
        .poll(() => runtime.panelRuntime(id)?.getSnapshot().query.status, {
          timeout: 2_000,
        })
        .toBe('success');
    }
    runtime.panelRuntime('p1')!.valueCandidates = field => ({
      field,
      search: () => Promise.reject(new Error(`no: ${PHONE}`)),
    });
    (runtime.panelRuntime('p2') as RecordViewRuntime).exportRows = () =>
      Promise.reject(new Error(`no: ${PHONE}`));
    const answers = [
      await call('field_lookup_values', {
        panelId: 'p1',
        field: 'status',
        mode: 'value_candidates',
      }),
      await call('view_explore', { action: 'export_csv', panelId: 'p2' }),
    ];
    expect(answers).toMatchObject([
      { ok: false, code: 'failed' },
      { ok: false, code: 'failed' },
    ]);
    expect(JSON.stringify(answers)).not.toContain(PHONE);
  });
});

describe('the title of a panel whose view is not running', () => {
  it('says no value its own view holds', async () => {
    const tabs = [
      { id: 't1', title: 'One' },
      { id: 't2', title: 'Two' },
    ];
    const { runtime, call } = await openBoard(
      board(
        [
          owned('p1', { tab: 't1' }),
          owned('p2', { tab: 't2', title: `Calls to ${PHONE}` }),
          // Held on a name the definition lacks.
          owned('p3', {
            tab: 't2',
            title: 'Calls to Ada',
            owned: {
              definitionId: 'orders',
              config: analysisConfig({
                filter: is('customer', 'Ada'),
              } as never),
            },
          }),
        ],
        { tabs },
      ),
      definition(),
    );
    expect(runtime.panelRuntime('p2')).toBeNull();
    const seen = JSON.stringify(await call('view_inspect'));
    expect(seen).toContain('"p3"');
    expect(seen).not.toContain(PHONE);
    expect(seen).not.toContain('Ada');
  });
});

describe('a press a tool sets up on a panel', () => {
  /** Orders whose system view `byContact` groups by the withheld number. */
  const grouping = () => {
    const base = orders({ sensitivity: pii });
    return orders(
      { sensitivity: pii },
      {
        views: [
          ...(base.views ?? []),
          {
            id: 'byContact',
            title: 'By contact',
            config: analysisConfig({
              groups: [{ type: 'terms', field: 'contact', alias: 'c' }],
            } as never),
          },
        ],
      },
    );
  };
  const byWarehouse = (id: string, more: object = {}) =>
    owned(id, {
      owned: {
        definitionId: 'orders',
        config: analysisConfig({
          groups: [{ type: 'terms', field: 'warehouse', alias: 'w' }],
        } as never),
      },
      ...more,
    });
  const page = { kind: 'url', url: '/calls/{{c}}' };
  it('is judged against the view the same edit gives the panel', async () => {
    const { call } = await openBoard(board([byWarehouse('p1')]), grouping());
    expect(
      await call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { click: page, instanceId: 'system:orders:byContact' },
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
  });

  it('stays judged when a later edit gives the panel another view', async () => {
    const { runtime, call } = await openBoard(
      board([byWarehouse('p1')]),
      grouping(),
    );
    runtime.apply();
    await expect
      .poll(() => runtime.panelRuntime('p1')?.getSnapshot().query.status, {
        timeout: 2_000,
      })
      .toBe('success');
    const update = (panelSpec: object) =>
      call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: panelSpec as ToolJsonObject,
      });
    expect(await update({ click: page })).toMatchObject({ ok: true });
    expect(
      await update({ instanceId: 'system:orders:byContact' }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(await update({ instanceId: 'system:orders:all' })).toMatchObject({
      ok: true,
    });
  });

  it('is judged by the view the board owns while that view is not running', async () => {
    const tabs = [
      { id: 't1', title: 'One' },
      { id: 't2', title: 'Two' },
    ];
    const { runtime, call } = await openBoard(
      board(
        [
          byWarehouse('p0', { tab: 't1' }),
          owned('p1', {
            tab: 't2',
            owned: {
              definitionId: 'orders',
              config: analysisConfig({
                groups: [{ type: 'terms', field: 'contact', alias: 'c' }],
              } as never),
            },
          }),
        ],
        { tabs },
      ),
      grouping(),
    );
    expect(runtime.panelRuntime('p1')).toBeNull();
    expect(
      await call('dashboard_control', {
        action: 'update_panel',
        panelId: 'p1',
        panelSpec: { click: page },
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
  });
});

describe('the title of a panel a withheld filter narrows through a shown field', () => {
  it('says no value of that filter', async () => {
    const { runtime, call } = await openBoard(
      board(
        [
          {
            ...calls('p1'),
            instanceId: 'system:orders:all',
            bindings: [{ dashboardField: 'who', panelField: 'contact' }],
          },
          {
            ...calls('p2'),
            instanceId: 'system:orders:all',
            title: `Stock at ${PHONE}`,
            bindings: [{ dashboardField: 'who', panelField: 'warehouse' }],
          },
        ],
        {
          fields: [
            { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
          ],
        },
      ),
      definition(),
    );
    runtime.apply();
    await expect
      .poll(() => JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter), {
        timeout: 2_000,
      })
      .toContain(PHONE);
    const seen = JSON.stringify(await call('view_inspect'));
    expect(seen).toContain('"p2"');
    expect(seen).not.toContain(PHONE);
  });
});

describe('the title of a panel not running that a withheld filter narrows', () => {
  it('says no value of that filter', async () => {
    const tabs = [
      { id: 't1', title: 'One' },
      { id: 't2', title: 'Two' },
    ];
    const { runtime, call } = await openBoard(
      board(
        [
          {
            ...calls('p1', { tab: 't1' }),
            instanceId: 'system:orders:all',
            bindings: [{ dashboardField: 'who', panelField: 'contact' }],
          },
          {
            ...calls('p2', { tab: 't2' }),
            instanceId: 'system:plain:all',
            title: `Stock at ${PHONE}`,
            bindings: [{ dashboardField: 'who', panelField: 'warehouse' }],
          },
        ],
        {
          tabs,
          fields: [
            { name: 'who', label: 'Who', kind: 'string', default: [PHONE] },
          ],
        },
      ),
      definition(),
      [ordersDefinition({ id: 'plain', title: 'Plain' })],
    );
    expect(runtime.panelRuntime('p2')).toBeNull();
    const seen = JSON.stringify(await call('view_inspect'));
    expect(seen).toContain('"p2"');
    expect(seen).not.toContain(PHONE);
  });
});
