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
 * A board that stays open while its source describes itself anew. It keeps the
 * definition of a panel's view, and names its fields, as they were when it read
 * the panel; its filters are judged by the definition in force all the same.
 */

import type { FieldDescriptor } from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  type DashboardField,
  type DashboardViewConfig,
  type DataViewDefinition,
} from '@ahoo-wang/wow-view-engine';
import { definitionInForce } from '@ahoo-wang/wow-view-engine/spi';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { wiresOf } from '../../src/view/lookupModes.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import { withheldOnPanel } from '../../src/view/withheldBoard.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from '../fixtures/descriptor.js';
import { toolsOver } from './withheldOrdersFixture.js';

const pii = { level: 'pii', comparable: true } as const;
const marked = { sensitivity: { ...pii, aggregatable: true } };
const aliases = ['buyer'];
/** How a source may describe the buyer. */
const BUYER = {
  plain: describedField('buyer'),
  marked: describedField('buyer', marked),
  renamed: describedField('customer', { aliases }),
  both: describedField('customer', { ...marked, aliases }),
};

/** Orders, of whose fields the definition marks the card alone. */
function orders(more: Partial<DataViewDefinition> = {}): DataViewDefinition {
  const base = ordersDefinition();
  return ordersDefinition({
    fields: [
      ...base.fields,
      { name: 'card', label: 'Card', kind: 'enum', sensitivity: pii },
      {
        name: 'buyer',
        label: 'Buyer',
        kind: 'enum',
        options: [{ value: 'A', label: 'Ada' }],
      },
    ],
    ...more,
  });
}

const described = (version: string, buyer: FieldDescriptor) => {
  const said = ordersDescriptor({ version });
  const fields = [...said.fields, describedField('card'), buyer];
  return read({ ...said, fields });
};

const boardOf = (panel: object, panelField = 'buyer') =>
  dashboardConfig({
    fields: [{ name: 'who', label: 'Who', kind: 'enum' }] as DashboardField[],
    panels: [
      {
        id: 'p0',
        kind: 'view',
        title: 'Those of Ada',
        ...panel,
        bindings: [{ dashboardField: 'who', panelField }],
        layout: { x: 0, y: 0, w: 6, h: 4 },
      },
    ] as DashboardViewConfig['panels'],
  });

const REFERRED = { instanceId: 'system:orders:all' };
const OWNED = {
  owned: { definitionId: 'orders', config: analysisConfig() },
};
const PANELS = [
  ['it refers to', REFERRED],
  ['it owns', OWNED],
] as const;

/** A board open over orders, its filter `who` wired to `panelField` and holding Ada. */
async function opened(
  panel: object,
  first: FieldDescriptor = BUYER.plain,
  panelField?: string,
) {
  const { environment, advance } = testEnvironment();
  let now = described('1', first);
  const paged = vi.fn(testSource().paged);
  const engine = new ViewEngine({
    environment,
    resources: [
      {
        definition: orders(),
        source: testSource({ paged, describe: () => Promise.resolve(now) }),
      },
      { definition: { id: 'board', kind: 'dashboard', title: 'Board' } },
    ],
    store: new MemoryViewStore({
      instances: [
        {
          id: 'b1',
          definitionId: 'board',
          title: 'Main',
          scope: 'personal',
          revision: '1',
          config: boardOf(panel, panelField),
        },
      ],
    }),
  });
  const board = await engine.open('b1');
  if (board.kind !== 'dashboard') throw new Error('expected dashboard');
  await board.ready();
  board.setBuilding(true);
  board.setFilterValue('who', ['A']);
  // The panels run under what is typed once the typing stops.
  advance(1000);
  const openPanelInWorkbench = () => Promise.resolve(true);
  const call = toolsOver(engine, board, {
    editable: true,
    openPanelInWorkbench,
  });
  const control = (action: string, more: object = {}) =>
    call('dashboard_control', { action, panelId: 'p0', ...more });
  return {
    engine,
    board,
    paged,
    call,
    control,
    /** What the tools say of the filter and of its panel. */
    said: async () => {
      const seen = await call('view_inspect', { include: ['panels'] });
      const [filter] = seen.filters as readonly ToolJsonObject[];
      const [{ title }] = seen.panels as readonly ToolJsonObject[];
      const listed = await call('field_lookup_values', {
        source: 'dashboard_filter',
        field: 'who',
      });
      return { value: filter.value, title, listed: listed.code ?? 'ok' };
    },
    /** The source describes itself anew, its buyer as `buyer`. */
    describeAs: async (buyer: FieldDescriptor) => {
      now = described('2', buyer);
      advance(5 * 60 * 1000);
      board.refresh();
      await expect
        .poll(() => definitionInForce(engine, 'orders'))
        .toMatchObject({ narrowing: { version: '2' } });
    },
  };
}

const SHOWN = { value: ['A'], title: 'Those of Ada' };
const WITHHELD = {
  value: REDACTED_VALUE,
  title: 'Orders',
  listed: 'forbidden',
};

describe.each(PANELS)('a filter wired to a panel %s', (_whose, panel) => {
  it.each([
    ['marked', BUYER.marked],
    ['renamed and marked', BUYER.both],
  ])('is withheld once the source has %s its field', async (_how, buyer) => {
    const { control, describeAs, said } = await opened(panel);
    expect(await said()).toEqual({ ...SHOWN, listed: 'ok' });
    await describeAs(buyer);
    expect(await said()).toEqual(WITHHELD);
    expect(await control('remove_panel')).toMatchObject({
      code: 'forbidden',
    });
    // Opened by itself, its view withholds the value too.
    expect(await control('open_panel')).toMatchObject({ ok: true });
  });

  it('is shown on once the source has given its field another name', async () => {
    const { board, control, describeAs, engine, said } = await opened(panel);
    await describeAs(BUYER.renamed);
    expect(await said()).toMatchObject(SHOWN);
    // What a panel runs under, and what its answer ran under, name it by either.
    const handed = JSON.stringify(board.handOver('p0')?.scopeFilter);
    for (const name of ['buyer', 'customer']) {
      const scope = JSON.parse(handed.replace('buyer', name));
      expect(withheldOnPanel(board, engine, 'p0', scope)).toEqual(new Set());
    }
    expect(await control('remove_panel')).toMatchObject({ ok: true });
  });
});

describe('a wire of a board', () => {
  it('is not taken off a withheld field by another to a field renamed since', async () => {
    const { control, describeAs } = await opened(REFERRED, BUYER.plain, 'card');
    await describeAs(BUYER.renamed);
    for (const panelField of ['buyer', 'customer'])
      expect(
        await control('manage_filter', {
          filterSpec: { op: 'bind', name: 'who', panelId: 'p0', panelField },
        }),
      ).toMatchObject({ code: 'forbidden' });
  });

  it('is judged by what the board knows once its data is registered otherwise', async () => {
    const { control, engine, said } = await opened(REFERRED, BUYER.marked);
    expect(await said()).toEqual(WITHHELD);
    const { fields } = orders();
    engine.register({
      definition: orders({ fields: fields.filter(f => f.name !== 'buyer') }),
      source: testSource(),
    });
    expect(await said()).toEqual(WITHHELD);
    expect(await control('remove_panel')).toMatchObject({ code: 'forbidden' });
  });

  it('is read on once its data is no longer registered', async () => {
    const { control, engine, said } = await opened(REFERRED);
    engine.unregister('orders');
    expect(await said()).toEqual({ ...SHOWN, listed: 'ok' });
    expect(await control('remove_panel')).toMatchObject({ ok: true });
  });

  it.each([
    [
      'marked by the source alone',
      'buyer',
      { withheld: ['buyer'] },
      'is wired to a sensitive field',
    ],
    [
      'whose former name tells a secret',
      'password',
      { renamed: { password: 'warehouse' } },
      'is wired to a field masked by access policy',
    ],
    ['renamed', 'buyer', { renamed: { buyer: 'warehouse' } }, null],
  ])('to a field %s is judged by it', (_which, named, narrowing, withheld) => {
    const definition = {
      ...ordersDefinition(),
      narrowing: { version: '1', findings: [], ...narrowing },
    };
    const wires = wiresOf(
      'who',
      boardOf(REFERRED, named),
      () => definition,
      () => undefined,
    );
    expect(wires).toMatchObject([{ withheld }]);
  });
});

it('carries what a board holds by the name its field has now', async () => {
  const { board, call, describeAs, paged } = await opened(REFERRED);
  board.holdFilters({ values: { who: ['A'] } });
  await describeAs(BUYER.renamed);
  expect(
    await call('view_explore', {
      action: 'open_ad_hoc',
      targetDefinitionId: 'orders',
      adHoc: { kind: 'record', config: {}, showInWorkbench: false },
    }),
  ).toMatchObject({ ok: true, queryStatus: 'success' });
  expect(JSON.stringify(paged.mock.lastCall)).toContain('"customer"');
});
