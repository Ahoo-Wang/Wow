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

import {
  PagingMode,
  QueryModels,
  QueryValueKind,
  SensitivityLevel,
  TimeUnit,
  type QueryModelDescriptor,
  QueryValueTypes,
  QuerySemanticTypes,
  QueryFieldRoles,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  defineDataset,
  type DefineDatasetSpec,
  defineView,
} from '../src/index.js';
import { narrowDefinition } from '../src/capabilities/index.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

/** A wide table as a dataset's descriptor says it: root columns only. */
function dataset(
  overrides: Partial<QueryModelDescriptor> = {},
): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    model: QueryModels.DATASET,
    version: 'sha256:order-wide-1',
    record: { ...base.record, identity: 'order_id', rootOperators: [] },
    fields: [
      describedField('order_id'),
      describedField('tenant_id', { role: QueryFieldRoles.TENANT_ID }),
      describedField('city', { description: 'City' }),
      describedField('amount', {
        types: [QueryValueTypes.DECIMAL],
        description: 'GMV',
      }),
      describedField('updated_at', {
        semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
      }),
      describedField('depts', { kind: QueryValueKind.ARRAY }),
      describedField('phone', {
        sensitivity: { level: SensitivityLevel.DISPLAY, comparable: true },
      }),
    ],
    elements: [],
    ...overrides,
  };
}

describe('defineDataset', () => {
  it('lists every column, in the descriptor order, labelled by its description or path', () => {
    const definition = defineDataset(dataset(), {
      id: 'analytics.order_wide',
      source: 'analytics.order_wide',
      title: 'Order wide table',
      recordNoun: 'order',
    });
    expect(definition.kind).toBe('data');
    expect(definition.id).toBe('analytics.order_wide');
    expect(definition.source).toBe('analytics.order_wide');
    expect(definition.title).toBe('Order wide table');
    expect(definition.recordNoun).toBe('order');
    expect(definition.fields.map(field => field.name)).toEqual([
      'order_id',
      'tenant_id',
      'city',
      'amount',
      'updated_at',
      'depts',
      'phone',
    ]);
    expect(
      Object.fromEntries(definition.fields.map(f => [f.name, f.label])),
    ).toMatchObject({ city: 'City', amount: 'GMV', order_id: 'order_id' });
    expect(definition.record?.rowKey).toBe('order_id');
    expect(
      definition.described?.findings.filter(f => f.severity === 'error'),
    ).toEqual([]);
    // A sensitive column stays out of analyses: nothing groups or measures it.
    expect(JSON.stringify(definition.analysis)).toContain('"city"');
    expect(JSON.stringify(definition.analysis)).not.toContain('"phone"');
  });

  it('labels a column by its title, else its description, else its path', () => {
    const definition = defineDataset(
      dataset({
        fields: [
          describedField('order_id'),
          describedField('city', {
            title: 'City',
            description: 'Where it ships',
          }),
          describedField('amount', {
            types: [QueryValueTypes.DECIMAL],
            title: 'GMV',
          }),
          describedField('note', { description: 'A note' }),
        ],
      }),
      {
        id: 'analytics.order_wide',
        source: 'analytics.order_wide',
        title: 'Order wide table',
      },
    );
    expect(
      Object.fromEntries(definition.fields.map(f => [f.name, f.label])),
    ).toEqual({
      order_id: 'order_id',
      city: 'City',
      amount: 'GMV',
      note: 'A note',
    });
  });

  // A dataset's columns are scalars or arrays of strings; an array of objects
  // would need its entries written (`elements`), which nothing here writes.
  it('leaves out the fields of an element, and pages by cursor where the model only does', () => {
    const definition = defineDataset(
      dataset({
        record: {
          identity: 'order_id',
          paging: [PagingMode.LIST, PagingMode.CURSOR],
          rootOperators: [],
        },
        fields: [
          describedField('order_id'),
          describedField('lines', {
            kind: QueryValueKind.ARRAY,
            types: [QueryValueTypes.OBJECT],
          }),
          describedField('lines.sku', { scope: 'lines' }),
        ],
      }),
      { id: 'a.b', source: 'a.b', title: 'B' },
    );
    expect(definition.fields.map(field => field.name)).toEqual(['order_id']);
    expect(definition.record?.paging).toBe('cursor');
    expect(definition.recordNoun).toBeUndefined();
  });

  it("takes the host's words over the fields: labels, order, narrowing and hiding, never a column it lacks", () => {
    const definition = defineDataset(dataset(), {
      id: 'analytics.order_wide',
      source: 'analytics.order_wide',
      title: 'Orders',
      fields: {
        amount: 'Revenue',
        city: { sortable: false },
        phone: false,
        dropped: 'A column the dataset no longer has',
      },
    });
    expect(definition.fields.map(field => field.name)).toEqual([
      'amount',
      'city',
      'order_id',
      'tenant_id',
      'updated_at',
      'depts',
    ]);
    const label = (name: string) =>
      definition.fields.find(field => field.name === name)?.label;
    expect(label('amount')).toBe('Revenue');
    // A narrowing without a label keeps the derived one.
    expect(label('city')).toBe('City');
    expect(
      definition.described?.findings.filter(f => f.severity === 'error'),
    ).toEqual([]);
  });

  // A store may answer an object's keys in an order of its own: PostgreSQL's
  // `jsonb` gives the shorter ones first.
  it.each<{
    row: string;
    fields: DefineDatasetSpec['fields'];
    first: string[];
  }>([
    {
      row: 'by their positions, whatever the order of the keys',
      fields: {
        city: { position: 2 },
        amount: { label: 'Revenue', position: 1 },
        updated_at: { position: 0 },
      },
      first: ['updated_at', 'amount', 'city'],
    },
    {
      row: 'those without a position after, in key order',
      fields: {
        phone: 'Phone',
        updated_at: false,
        city: {},
        amount: { position: 5 },
        depts: { position: 0 },
      },
      first: ['depts', 'amount', 'phone', 'city'],
    },
    {
      row: 'in key order where none has one, as wordings were stored before',
      fields: { amount: 'Revenue', phone: false, city: {} },
      first: ['amount', 'city'],
    },
    {
      row: 'a position that is no number read as none',
      fields: {
        phone: { position: '0' as never },
        city: { position: null as never },
        amount: { position: 1 },
      },
      first: ['amount', 'phone', 'city'],
    },
  ])('puts the fields named first: $row (#10474)', ({ fields, first }) => {
    const definition = defineDataset(dataset(), {
      id: 'analytics.order_wide',
      source: 'analytics.order_wide',
      title: 'Orders',
      fields,
    });
    expect(
      definition.fields.map(field => field.name).slice(0, first.length),
    ).toEqual(first);
    expect(definition.described?.findings).toEqual([]);
  });

  /**
   * A column the descriptor keeps as a date string is a field that writes
   * its conditions as one, so the capability check the engine runs on open
   * admits it. It used to be read as epoch milliseconds: every dataset with
   * a date column was refused with `capability.field.temporal-mismatch`
   * (found by the analytics demo, analytics/demo).
   */
  it('keeps a date column as the descriptor keeps it, and one in epoch seconds in its unit', () => {
    const descriptor = dataset({
      fields: [
        describedField('order_id'),
        describedField('updated_at', {
          semantic: { type: QuerySemanticTypes.TEMPORAL_DATE },
        }),
        describedField('created_at', {
          types: [QueryValueTypes.INTEGER],
          semantic: {
            type: QuerySemanticTypes.TEMPORAL_EPOCH,
            timeUnit: TimeUnit.SECONDS,
          },
        }),
        describedField('paid_at', {
          types: [QueryValueTypes.INTEGER],
          semantic: { type: QuerySemanticTypes.TEMPORAL_EPOCH },
        }),
      ],
    } as Partial<QueryModelDescriptor>);
    const definition = defineDataset(descriptor, {
      id: 'a.b',
      source: 'a.b',
      title: 'B',
    });
    const field = (name: string) =>
      definition.fields.find(entry => entry.name === name);
    expect(field('updated_at')).toMatchObject({
      kind: 'date',
      temporal: { type: 'date' },
    });
    expect(field('created_at')).toMatchObject({
      kind: 'datetime',
      temporal: { type: 'epoch', timeUnit: TimeUnit.SECONDS },
    });
    // Milliseconds is the field's own default, left unsaid.
    expect(field('paid_at')?.temporal).toBeUndefined();
    expect(
      narrowDefinition(
        definition,
        descriptor,
        builtinFieldKindRegistry,
      ).findings.map(found => found.code),
    ).not.toContain('capability.field.temporal-mismatch');
  });

  it('falls back to derived words for blank field labels, title and recordNoun (#8099)', () => {
    const definition = defineDataset(dataset(), {
      id: 'analytics.order_wide',
      source: 'analytics.order_wide',
      title: '   ',
      recordNoun: '  ',
      fields: {
        city: '',
        amount: '   ',
        order_id: { label: '', sortable: false },
        depts: { label: '   ', sortable: false },
      },
    });
    expect(definition.title).toBe('analytics.order_wide');
    expect(definition.recordNoun).toBeUndefined();
    const field = (name: string) =>
      definition.fields.find(entry => entry.name === name);
    expect(field('city')?.label).toBe('City');
    expect(field('amount')?.label).toBe('GMV');
    expect(field('order_id')?.label).toBe('order_id');
    expect(field('order_id')?.sortable).toBeUndefined();
    expect(field('depts')?.label).toBe('depts');
    expect(definition.described?.findings).toEqual([]);
  });

  it('skips null and malformed field entries safely and records an Issue at their path (#8099)', () => {
    const definition = defineDataset(dataset(), {
      id: 'analytics.order_wide',
      source: 'analytics.order_wide',
      title: 'Orders',
      fields: {
        city: null as never,
        amount: 42 as never,
        phone: true as never,
      },
    });
    // The dataset still keeps its columns with their derived labels and does not throw.
    const labels = Object.fromEntries(
      definition.fields.map(field => [field.name, field.label]),
    );
    expect(labels.city).toBe('City');
    expect(labels.amount).toBe('GMV');
    expect(labels.phone).toBe('phone');
    expect(definition.described?.findings).toEqual([
      {
        code: 'definition.field.invalid',
        severity: 'warning',
        path: ['fields', 'city'],
        params: { field: 'city' },
      },
      {
        code: 'definition.field.invalid',
        severity: 'warning',
        path: ['fields', 'amount'],
        params: { field: 'amount' },
      },
      {
        code: 'definition.field.invalid',
        severity: 'warning',
        path: ['fields', 'phone'],
        params: { field: 'phone' },
      },
    ]);

    // A non-object `fields` member also records an Issue without throwing.
    const badFields = defineDataset(dataset(), {
      id: 'analytics.order_wide',
      source: 'analytics.order_wide',
      title: 'Orders',
      fields: null as never,
    });
    expect(badFields.fields.map(field => field.name)).toContain('city');
    expect(badFields.described?.findings).toContainEqual({
      code: 'definition.field.invalid',
      severity: 'warning',
      path: ['fields'],
      params: { field: 'fields' },
    });
  });

  it('hides fields with FieldSpec.hidden: true alongside legacy false, and shows hidden: false (#8087)', () => {
    const desc = dataset();
    const definition = defineDataset(desc, {
      id: 'analytics.order_wide',
      source: 'analytics.order_wide',
      title: 'Orders',
      fields: {
        amount: { label: 'Revenue', sortable: false, hidden: true },
        city: { label: 'City', sortable: false, hidden: false },
        phone: false,
      },
    });
    expect(definition.fields.map(f => f.name)).toEqual([
      'city',
      'order_id',
      'tenant_id',
      'updated_at',
      'depts',
    ]);
    expect(definition.fields[0]).toMatchObject({
      name: 'city',
      label: 'City',
    });
    expect(definition.fields[0]?.sortable).toBeUndefined();

    const view = defineView(desc, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: {
        order_id: 'Order',
        city: { label: 'City', hidden: true },
        amount: { label: 'Amount', hidden: false },
      },
    });
    expect(view.fields.map(f => f.name)).toEqual(['order_id', 'amount']);
  });

  it('resolves built-in Wow system field labels when descriptor omits title and description (#9628)', () => {
    const definition = defineDataset(
      dataset({
        fields: [
          describedField('order_id', { title: '订单号' }),
          describedField('tenant_id', { role: QueryFieldRoles.TENANT_ID }),
          describedField('space_id'),
          describedField('commit_time', {
            types: [QueryValueTypes.INTEGER],
            semantic: { type: QuerySemanticTypes.TEMPORAL_EPOCH },
          }),
        ],
      }),
      {
        id: 'crm.orders',
        source: 'crm.orders',
        title: '订单宽表',
      },
    );
    const labelOf = (name: string) =>
      definition.fields.find(field => field.name === name)?.label;
    expect(labelOf('order_id')).toBe('订单号');
    expect(labelOf('tenant_id')).not.toBe('tenant_id');
    expect(labelOf('space_id')).not.toBe('space_id');
    expect(labelOf('commit_time')).not.toBe('commit_time');
  });

  it('applies valueLabels in place without changing column order or emitting undescribed option findings (#9628)', () => {
    const definition = defineDataset(
      dataset({
        fields: [
          describedField('order_id', { title: '订单号' }),
          describedField('city', { title: '城市' }),
          describedField('status', { title: '状态' }),
          describedField('stage', {
            title: '阶段',
            enum: [{ value: 'OPEN' }, { value: 'WON' }],
          }),
          describedField('channel', { title: '渠道' }),
        ],
      }),
      {
        id: 'crm.orders',
        source: 'crm.orders',
        title: '订单宽表',
        valueLabels: {
          status: {
            FINISHED: { label: '已完成', tone: 'success' },
            CONFIRMED: '已确认',
          },
          stage: {
            OPEN: '跟进中',
            WON: { label: '已赢单', tone: 'success' },
            EXTRA_UNUSED: '其他表状态',
          },
          channel: { phone: '电话', email: '邮件' },
          nonexistent: { X: '忽略' },
        },
      },
    );

    // Exact descriptor column order preserved.
    expect(definition.fields.map(field => field.name)).toEqual([
      'order_id',
      'city',
      'status',
      'stage',
      'channel',
    ]);
    const status = definition.fields.find(f => f.name === 'status');
    expect(status?.kind).toBe('enum');
    expect(status?.options).toEqual([
      { value: 'FINISHED', label: '已完成', tone: 'success' },
      { value: 'CONFIRMED', label: '已确认' },
    ]);
    const stage = definition.fields.find(f => f.name === 'stage');
    expect(stage?.kind).toBe('enum');
    expect(stage?.options).toEqual([
      { value: 'OPEN', label: '跟进中' },
      { value: 'WON', label: '已赢单', tone: 'success' },
    ]);
    const channel = definition.fields.find(f => f.name === 'channel');
    expect(channel?.kind).toBe('enum');
    expect(channel?.options).toEqual([
      { value: 'phone', label: '电话' },
      { value: 'email', label: '邮件' },
    ]);
    // Zero error findings even when shared valueLabels contains extra keys for an enum field.
    expect(
      definition.described?.findings.filter(f => f.severity === 'error'),
    ).toEqual([]);

    // Tuple-form valueLabels, string/object field overrides, and explicit field.options precedence.
    const withOverrides = defineDataset(
      dataset({
        fields: [
          describedField('order_id', { title: '订单号' }),
          describedField('status', { title: '状态' }),
          describedField('stage', {
            title: '阶段',
            enum: [{ value: 'OPEN' }, { value: 'WON' }],
          }),
          describedField('priority', {
            title: '优先级',
            enum: [{ value: 'HIGH' }],
          }),
        ],
      }),
      {
        id: 'crm.orders',
        source: 'crm.orders',
        title: '订单宽表',
        fields: {
          status: '当前状态',
          stage: { label: '商机阶段', options: { OPEN: '自定义跟进' } },
        },
        valueLabels: {
          status: { FINISHED: '已完成' },
          stage: [
            ['OPEN', '被覆盖'],
            ['WON', '已赢单'],
            ['UNKNOWN', '忽略'],
          ],
          priority: [['NO_MATCH', '忽略']],
        },
      },
    );
    expect(
      withOverrides.fields.find(f => f.name === 'status')?.options,
    ).toEqual([{ value: 'FINISHED', label: '已完成' }]);
    expect(withOverrides.fields.find(f => f.name === 'stage')?.options).toEqual(
      [
        { value: 'OPEN', label: '自定义跟进' },
        { value: 'WON', label: 'WON' },
      ],
    );
    expect(
      withOverrides.fields.find(f => f.name === 'priority')?.options,
    ).toEqual([{ value: 'HIGH', label: 'HIGH' }]);
  });
});
