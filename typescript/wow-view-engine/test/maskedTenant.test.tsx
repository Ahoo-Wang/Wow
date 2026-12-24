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
 * A masked tenant, or a masked id, is none: no action is sent to it, and the
 * record says why (#10154).
 */

import { cleanup, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DataViewDefinition, RecordAction } from '../src/index.js';
import { useRecordActions } from '../src/react/useRecordActions.js';
import { recordProjection } from '../src/record/compile.js';
import { actionsOver } from '../src/runtime/actionNeeds.js';
import { actionState, splitFor } from '../src/runtime/actions.js';
import { actionHarness } from '../src/testing/actions.js';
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

/** An action of the host sent to the customer an order names, in its tenant. */
const block: RecordAction = {
  id: 'block',
  label: 'Block',
  needs: ['customer', 'tenant'],
  run: () => Promise.resolve(),
};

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
    const over = actionsOver([block], { definition: masked })!;
    const state = actionState(over[0]!, row, now);
    expect(state).toMatchObject(WITHHELD);
    expect(state.reason).toContain('label.action.target-withheld');
    expect(splitFor(over[0]!, ['o-1'], () => row, now)).toMatchObject({
      able: [],
    });
  });

  it('is refused with the same reason when the row lacks a field it needs (#10671)', () => {
    const over = actionsOver([block], { definition: definition() })!;
    const missingTenant = { key: 'o-2', data: { customer: 'c-1' } };
    const state = actionState(over[0]!, missingTenant, now);
    expect(state).toMatchObject(WITHHELD);
    expect(state.reason).toContain('label.action.target-withheld');
  });

  it('is judged by the masks the source has now', () => {
    const runtime = { definition: definition() };
    const [over] = actionsOver([block], runtime)!;
    expect(actionState(over!, row, now).available).toBe(true);
    runtime.definition = definition({ maskedColumns: ['tenant'] });
    expect(actionState(over!, row, now)).toMatchObject(WITHHELD);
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
    const { result } = renderHook(() =>
      useRecordActions({ actions: [block], table, runtime: masked }),
    );
    const [view] = result.current.forRow(row, 'row');
    expect(view).toMatchObject({ available: false });
    expect(view!.reason).toContain('label.action.target-withheld');
    const harness = actionHarness([block], [row], {
      now: () => now.now,
      runtime: masked,
    });
    expect(harness.state(block.id, 'o-1')).toMatchObject(WITHHELD);
  });

  it('take the actions as declared without it', () => {
    const { result } = renderHook(() =>
      useRecordActions({ actions: [block], table }),
    );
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
    const nestedRow = {
      key: 'o-1',
      data: { customer: 'c-1', tenant: { id: 't-1' } },
    };
    const [taken] = actionsOver(needing, { definition: declared })!;
    expect(actionState(taken!, nestedRow, now).available).toBe(true);
    const [refused] = actionsOver(needing, { definition: closed })!;
    expect(actionState(refused!, nestedRow, now)).toMatchObject(WITHHELD);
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
