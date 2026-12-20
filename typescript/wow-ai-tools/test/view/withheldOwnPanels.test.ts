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
import type {
  DashboardViewConfig,
  FilterNode,
  RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { analysisConfig, recordConfig } from '../fixtures.js';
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
        ],
        { tabs },
      ),
      definition(),
    );
    expect(runtime.panelRuntime('p2')).toBeNull();
    const seen = JSON.stringify(await call('view_inspect'));
    expect(seen).toContain('"p2"');
    expect(seen).not.toContain(PHONE);
  });
});
