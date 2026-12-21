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
 * A masked tenant, or a masked id, is none: no action is sent to it and no
 * state is asked of it, and the record says why (#10154).
 */

import { cleanup, render, renderHook, screen } from '@testing-library/react';
import type { DatasetActionsClient } from '@ahoo-wang/wow-client';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DataViewDefinition } from '../src/index.js';
import { useRecordActions } from '../src/react/useRecordActions.js';
import { recordProjection } from '../src/record/compile.js';
import { actionsOver } from '../src/runtime/actionNeeds.js';
import { actionState, splitFor } from '../src/runtime/actions.js';
import { datasetReferenceActions } from '../src/runtime/datasetActions.js';
import { actionHarness } from '../src/testing/actions.js';
import { buildAutoStateDetail } from '../src/ui/workbench/AutoStateDetail.js';
import { ordersDefinition, recordConfig } from './fixtures.js';

afterEach(cleanup);

/** Orders whose `customer` names an entity in the tenant of `tenant`. */
const definition = (
  access: Partial<NonNullable<DataViewDefinition['access']>> = {},
  tenant: object = {},
): DataViewDefinition => {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'customer',
        label: 'Customer',
        kind: 'reference',
        reference: {
          contextName: 'crm',
          aggregateName: 'customer',
          tenantField: 'tenant',
        },
      },
      { name: 'tenant', label: 'Tenant', kind: 'string', ...tenant },
    ],
    access: { scoped: true, maskedColumns: [], ...access },
  };
};
const row = { key: 'o-1', data: { customer: 'c-1', tenant: 't-1' } };
const now = { now: new Date('2026-12-20T00:00:00Z') };
const WITHHELD = { hidden: false, available: false };

function blockAction(send = vi.fn(() => Promise.resolve('sent'))) {
  const { actions } = datasetReferenceActions({
    client: { send },
    entryOrPath: '/wow/dataset/shop/orders/actions',
    referenceActions: {
      fields: [
        {
          field: 'customer',
          context: 'crm',
          aggregate: 'customer',
          tenantField: 'tenant',
          commands: [{ name: 'block', inputs: [] }],
        },
      ],
    },
  });
  return { actions, send };
}

describe('an action on the entity a record names', () => {
  it.each([
    ['its tenant is masked', definition({ maskedColumns: ['tenant'] })],
    ['its id is masked', definition({ maskedColumns: ['customer'] })],
    [
      'its tenant is masked by a join',
      definition({
        joinMasks: [{ dataset: 'crm.customers', columns: ['tenant'] }],
      } as never),
    ],
    ['its tenant is never handed out', definition({}, { projectable: false })],
  ])('is refused with why where %s', (_what, masked) => {
    const { actions } = blockAction();
    const over = actionsOver(actions, { definition: masked })!;
    const state = actionState(over[0]!, row, now);
    expect(state).toMatchObject(WITHHELD);
    expect(state.reason).toContain('label.action.target-withheld');
    expect(splitFor(over[0]!, ['o-1'], () => row, now)).toMatchObject({
      able: [],
    });
  });

  it('is judged by the masks the source has now', () => {
    const runtime = { definition: definition() };
    const { actions } = blockAction();
    const [block] = actionsOver(actions, runtime)!;
    expect(actionState(block!, row, now).available).toBe(true);
    runtime.definition = definition({ maskedColumns: ['tenant'] });
    expect(actionState(block!, row, now)).toMatchObject(WITHHELD);
  });

  it('is sent to the tenant the record names, and to none where it says none', async () => {
    const { actions, send } = blockAction();
    const [block] = actionsOver(actions, { definition: definition() })!;
    const { signal } = new AbortController();
    await block!.run(row, {}, { signal });
    await block!.run(
      { key: 'o-2', data: { customer: 'c-1', tenant: null } },
      {},
      { signal },
    );
    expect(send.mock.calls.map(call => (call as unknown[])[3])).toEqual([
      { target: { id: 'c-1', tenantId: 't-1' }, body: {} },
      { target: { id: 'c-1' }, body: {} },
    ]);
  });

  it('leaves an action that needs nothing as the host declared it', () => {
    const plain = [{ id: 'note', label: 'Note', run: () => Promise.resolve() }];
    expect(actionsOver(plain, { definition: definition() })).toBe(plain);
    expect(actionsOver(undefined, null)).toBeUndefined();
    const refusing = [
      { ...plain[0]!, needs: ['customer'], available: () => 'Closed' },
    ];
    const [over] = actionsOver(refusing, { definition: definition() })!;
    expect(actionState(over!, row, now).reason).toBe('Closed');
  });
});

describe("a host's own surface and its tests", () => {
  const masked = { definition: definition({ maskedColumns: ['tenant'] }) };
  const table = {
    rows: [row],
    selection: [],
    selectedRows: [],
    select: () => {},
    refresh: () => {},
  };

  it('refuse the action where they are given the view', () => {
    const { actions } = blockAction();
    const { result } = renderHook(() =>
      useRecordActions({ actions, table, runtime: masked }),
    );
    const [view] = result.current.forRow(row, 'row');
    expect(view).toMatchObject({ available: false });
    expect(view!.reason).toContain('label.action.target-withheld');
    const harness = actionHarness(actions, [row], {
      now: () => now.now,
      runtime: masked,
    });
    expect(harness.state(actions[0]!.id, 'o-1')).toMatchObject(WITHHELD);
  });

  it('take the actions as declared without it', () => {
    const { actions } = blockAction();
    const { result } = renderHook(() => useRecordActions({ actions, table }));
    expect(result.current.forRow(row, 'row')[0]).toMatchObject({
      available: true,
    });
  });
});

describe('what an action needs', () => {
  it('counts a column the dataset masks that the view does not declare', () => {
    const base = definition({ maskedColumns: ['region'] });
    const [over] = actionsOver(
      [{ id: 'move', label: 'Move', needs: ['region'], run: vi.fn() }],
      { definition: base },
    )!;
    expect(actionState(over!, row, now)).toMatchObject(WITHHELD);
  });

  it('counts a path inside a masked field as that field', () => {
    const [over] = actionsOver(
      [{ id: 'move', label: 'Move', needs: ['tenant.id'], run: vi.fn() }],
      { definition: definition({ maskedColumns: ['tenant'] }) },
    )!;
    expect(actionState(over!, row, now)).toMatchObject(WITHHELD);
  });

  it('counts a path inside a masked column the view does not declare', () => {
    const [over] = actionsOver(
      [{ id: 'move', label: 'Move', needs: ['region.code'], run: vi.fn() }],
      { definition: definition({ maskedColumns: ['region'] }) },
    )!;
    expect(actionState(over!, row, now)).toMatchObject(WITHHELD);
  });

  it('takes a path inside a field never handed out only where the view declares it handed out', () => {
    const closed = definition({}, { projectable: false });
    const declared = {
      ...closed,
      fields: [
        ...closed.fields,
        { name: 'tenant.id', label: 'Tenant id', kind: 'string' as const },
      ],
    };
    const needing = [
      { id: 'move', label: 'Move', needs: ['tenant.id'], run: vi.fn() },
    ];
    const [taken] = actionsOver(needing, { definition: declared })!;
    expect(actionState(taken!, row, now).available).toBe(true);
    const [refused] = actionsOver(needing, { definition: closed })!;
    expect(actionState(refused!, row, now)).toMatchObject(WITHHELD);
  });

  it('reads a frozen action of the host without throwing', () => {
    const frozen = Object.freeze({
      id: 'note',
      label: 'Note',
      needs: ['tenant'],
      available: () => true as const,
      run: vi.fn(),
    });
    const [over] = actionsOver([frozen], { definition: definition() })!;
    expect(actionState(over!, row, now).available).toBe(true);
  });
});

describe('the state of the entity a record names', () => {
  const drawn = (asked: DataViewDefinition) => {
    const readState = vi.fn(() => Promise.resolve({ state: { name: 'Ada' } }));
    const detail = buildAutoStateDetail(
      { readState } as unknown as DatasetActionsClient,
      [
        {
          entryOrPath: '/wow/dataset/shop/orders/actions',
          field: 'customer',
          tenantField: 'tenant',
        },
      ],
    );
    const [section] = detail.sections!({
      row,
      complete: true,
      runtime: { definition: asked } as never,
      refresh: () => {},
    });
    render(<>{section!.render()}</>);
    return readState;
  };

  it('is not asked for in a masked tenant, and says why', () => {
    const readState = drawn(definition({ maskedColumns: ['tenant'] }));
    expect(readState).not.toHaveBeenCalled();
    expect(screen.getByText(/withholds whose record this is/)).toBeTruthy();
  });

  it('is asked for in the tenant the record names', () => {
    const [call] = drawn(definition()).mock.calls as unknown as unknown[][];
    expect(call![2]).toEqual({ id: 'c-1', tenantId: 't-1' });
  });
});

it('brings the tenant a shown reference names its target in', () => {
  const config = recordConfig();
  const showing = {
    ...config,
    table: {
      ...config.table,
      columns: [{ field: 'id' }, { field: 'customer' }],
    },
  };
  expect(recordProjection(definition(), showing).include).toContain('tenant');
  expect(recordProjection(definition(), config).include).not.toContain(
    'tenant',
  );
  expect(
    recordProjection(definition({}, { projectable: false }), showing).include,
  ).not.toContain('tenant');
});
