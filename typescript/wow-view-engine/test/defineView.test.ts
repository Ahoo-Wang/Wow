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
  AggregationDateUnit,
  AggregationGroupType,
  QueryValueKind,
  SensitivityLevel,
  type QueryModelDescriptor,
  QueryValueTypes,
  QuerySemanticTypes,
  ComparisonOperator,
  FilterOperator,
  AggregationFunction,
  PagingMode,
  TimeUnit,
  type DynamicFieldDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import { narrowDefinition } from '../src/capabilities/index.js';
import {
  TEMPORAL_FIELD_KIND_IDS,
  builtinFieldKindRegistry,
  defineView,
  validateDefinition,
  type DefineViewSpec,
  type Issue,
} from '../src/index.js';
import { say, textKeyOf } from '../src/model/index.js';
import { BUILTIN_SYSTEM_FIELD_LABEL_KEYS } from '../src/runtime/define/fields.js';
import { en, zhCN } from '../src/ui/index.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';
import { recordConfig } from './fixtures.js';

/**
 * A model with one of each thing a descriptor says: text, a category with
 * values, a number, a flag, a moment, an array of entries, a deprecated
 * path and two protected ones.
 */
function descriptor(): QueryModelDescriptor {
  const base = ordersDescriptor();
  return {
    ...base,
    version: 'sha256:define-1',
    fields: [
      describedField('id'),
      describedField('status', {
        enum: [
          { value: 'PENDING', description: 'Pending' },
          { value: 'SHIPPED' },
          { value: 'CANCELLED' },
        ],
        description: 'Order status',
      }),
      describedField('amount', { types: [QueryValueTypes.DECIMAL] }),
      describedField('paid', { types: [QueryValueTypes.BOOLEAN] }),
      describedField('createdAt', {
        types: [QueryValueTypes.INTEGER],
        semantic: { type: QuerySemanticTypes.TEMPORAL_EPOCH },
      }),
      describedField('legacy', { deprecated: { message: 'use status' } }),
      describedField('email', {
        sensitivity: { level: SensitivityLevel.DISPLAY, comparable: true },
      }),
      describedField('secret', {
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
        },
        filter: { operators: [] },
        sort: { paged: false, cursor: false },
      }),
      describedField('lines', {
        types: [QueryValueTypes.OBJECT],
        kind: QueryValueKind.ARRAY,
      }),
      describedField('lines.sku', { scope: 'lines' }),
      describedField('lines.qty', {
        scope: 'lines',
        types: [QueryValueTypes.INTEGER],
      }),
      describedField('noted', {
        sort: { paged: false, cursor: false },
      }),
    ],
    elements: [{ path: 'lines', filter: true, aggregate: true }],
  };
}

function define(spec: Partial<DefineViewSpec> = {}) {
  return defineView(descriptor(), {
    id: 'orders',
    source: 'orders',
    title: 'Orders',
    fields: { id: 'Order' },
    ...spec,
  });
}

const codes = (found: readonly Issue[]) => found.map(entry => entry.code);

describe('defineView', () => {
  it('shows the fields listed, in the order listed, and no other', () => {
    const definition = define({
      fields: { amount: 'Amount', id: 'Order', status: 'Status' },
    });
    expect(definition.fields.map(field => field.name)).toEqual([
      'amount',
      'id',
      'status',
    ]);
    expect(definition.kind).toBe('data');
    expect(definition.described).toMatchObject({
      version: 'sha256:define-1',
      findings: [],
      // What sorts and aggregates is left to the source (D67).
      open: { sort: ['amount', 'id', 'status'] },
    });
  });

  it('reads each kind off the descriptor', () => {
    const { fields } = define({
      fields: {
        id: 'Order',
        amount: 'Amount',
        paid: 'Paid',
        createdAt: 'Created',
        status: 'Status',
      },
    });
    expect(fields.map(field => [field.name, field.kind])).toEqual([
      ['id', 'string'],
      ['amount', 'number'],
      ['paid', 'boolean'],
      ['createdAt', 'datetime'],
      ['status', 'enum'],
    ]);
  });

  it('reads a map key’s kind and time off its dynamic pattern, as a field’s', () => {
    const pattern = (
      name: string,
      semantic?: DynamicFieldDescriptor['semantic'],
    ): DynamicFieldDescriptor => ({
      pattern: `${name}.{key}`,
      types: [QueryValueTypes.INTEGER],
      kind: QueryValueKind.SCALAR,
      nullable: true,
      ...(semantic ? { semantic } : {}),
      filter: { operators: [FilterOperator.EQ, FilterOperator.PERIOD] },
      sort: { paged: true, cursor: false },
    });
    const described = {
      ...descriptor(),
      dynamic: [
        pattern('deadlines', { type: QuerySemanticTypes.TEMPORAL_EPOCH }),
        pattern('reminders', {
          type: QuerySemanticTypes.TEMPORAL_EPOCH,
          timeUnit: TimeUnit.SECONDS,
        }),
        pattern('counts'),
      ],
    };
    const definition = defineView(described, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: {
        id: 'Order',
        'deadlines.a': 'Deadline',
        'reminders.a': 'Reminder',
        'counts.a': 'Count',
      },
    });
    const field = (name: string) =>
      definition.fields.find(entry => entry.name === name);
    expect(field('deadlines.a')?.kind).toBe('datetime');
    // Milliseconds is the field's own default, left unsaid.
    expect(field('deadlines.a')?.temporal).toBeUndefined();
    expect(field('reminders.a')).toMatchObject({
      kind: 'datetime',
      temporal: { type: 'epoch', timeUnit: TimeUnit.SECONDS },
    });
    expect(field('counts.a')?.kind).toBe('number');
    expect(
      codes(
        narrowDefinition(definition, described, builtinFieldKindRegistry)
          .findings,
      ),
    ).not.toContain('capability.field.temporal-mismatch');
  });

  it('keeps a yes-or-no field one when the host names its two answers', () => {
    const [paid] = define({
      fields: {
        paid: { label: 'Paid', options: { true: '已付', false: '未付' } },
      },
    }).fields;
    expect(paid).toMatchObject({
      kind: 'boolean',
      options: [
        { value: 'true', label: '已付' },
        { value: 'false', label: '未付' },
      ],
    });
  });

  it('keeps a moment’s seconds in a table cell where the host asks', () => {
    const { fields } = define({
      fields: {
        id: 'Order',
        createdAt: { label: 'Created', timePrecision: 'second' },
      },
    });
    expect(fields[1]).toMatchObject({
      name: 'createdAt',
      kind: 'datetime',
      timePrecision: 'second',
    });
  });

  it('lists a category’s values, the host’s first in its words, one hidden', () => {
    const [status] = define({
      fields: {
        status: {
          label: 'Status',
          options: {
            SHIPPED: { label: 'Shipped', tone: 'success' },
            CANCELLED: false,
          },
        },
      },
    }).fields;
    expect(status.options).toEqual([
      { value: 'SHIPPED', label: 'Shipped', tone: 'success' },
      { value: 'PENDING', label: 'Pending' },
    ]);
  });

  it('refuses a value the descriptor does not list', () => {
    const definition = define({
      fields: { status: { label: 'Status', options: { LOST: 'Lost' } } },
    });
    expect(codes(definition.described?.findings ?? [])).toEqual([
      'definition.option.undescribed',
    ]);
  });

  it('labels an unlabelled field by its description, and notes it', () => {
    const definition = define({ fields: { status: {} } });
    expect(definition.fields[0].label).toBe('Order status');
    expect(definition.described?.findings).toEqual([
      expect.objectContaining({
        code: 'definition.field.unlabelled',
        severity: 'note',
      }),
    ]);
  });

  it('labels an unlabelled field by its title, else its description, else its path', () => {
    const base = descriptor();
    const titled = {
      ...base,
      fields: base.fields.map(field =>
        field.path === 'status'
          ? { ...field, title: 'Status' }
          : field.path === 'amount'
            ? { ...field, title: 'Amount' }
            : field,
      ),
    };
    const definition = defineView(titled, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: { id: 'Order', status: {}, amount: {}, paid: {} },
    });
    expect(
      Object.fromEntries(definition.fields.map(f => [f.name, f.label])),
    ).toEqual({
      // The title is the word a label is, ahead of the description beside it.
      id: 'Order',
      status: 'Status',
      amount: 'Amount',
      // Neither: the path, as before.
      paid: 'paid',
    });
    // The host's own label is still ahead of every word of the descriptor.
    expect(
      defineView(titled, {
        id: 'orders',
        source: 'orders',
        title: 'Orders',
        fields: { status: { label: 'State' } },
      }).fields[0].label,
    ).toBe('State');
  });

  it('provides built-in en and zhCN fallback labels for Wow snapshot metadata fields', () => {
    const systemFields = [
      'aggregateId',
      'tenantId',
      'ownerId',
      'spaceId',
      'version',
      'deleted',
      'firstEventTime',
      'lastEventTime',
      'commitTime',
      'firstOperator.id',
      'operator.id',
    ] as const;
    const base = descriptor();
    const withSystem = {
      ...base,
      fields: [
        ...base.fields,
        ...systemFields.map(path =>
          describedField(path, {
            types: [QueryValueTypes.STRING],
            filter: { operators: [FilterOperator.EQ] },
          }),
        ),
      ],
    };
    const definition = defineView(withSystem, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: Object.fromEntries(systemFields.map(path => [path, {}])),
    });

    expect(definition.described?.findings ?? []).toEqual([]);
    expect(
      new Set(
        definition.fields
          .map(field => textKeyOf(field.label))
          .filter((key): key is string => key !== null),
      ),
    ).toEqual(BUILTIN_SYSTEM_FIELD_LABEL_KEYS);
    for (const key of BUILTIN_SYSTEM_FIELD_LABEL_KEYS) {
      expect(en).toHaveProperty(key);
      expect(zhCN).toHaveProperty(key);
    }
    expect(
      Object.fromEntries(
        definition.fields.map(field => [field.name, say(field.label, en)]),
      ),
    ).toEqual({
      aggregateId: 'Aggregate ID',
      tenantId: 'Tenant ID',
      ownerId: 'Owner ID',
      spaceId: 'Space ID',
      version: 'Version',
      deleted: 'Deleted',
      firstEventTime: 'Created at',
      lastEventTime: 'Updated at',
      commitTime: 'Committed at',
      'firstOperator.id': 'Created by',
      'operator.id': 'Updated by',
    });
    expect(
      Object.fromEntries(
        definition.fields.map(field => [field.name, say(field.label, zhCN)]),
      ),
    ).toEqual({
      aggregateId: '聚合 ID',
      tenantId: '租户 ID',
      ownerId: '所有者 ID',
      spaceId: '空间 ID',
      version: '版本',
      deleted: '已删除',
      firstEventTime: '创建时间',
      lastEventTime: '更新时间',
      commitTime: '提交时间',
      'firstOperator.id': '创建人',
      'operator.id': '更新人',
    });

    // Host override still takes precedence over built-in metadata labels.
    const overridden = defineView(withSystem, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: { aggregateId: 'Order ID' },
    });
    expect(overridden.fields[0].label).toBe('Order ID');
    expect(TEMPORAL_FIELD_KIND_IDS).toEqual(['date', 'datetime']);
  });

  it('labels ClickHouse snake_case dataset system columns without unlabelled warnings (#9483)', () => {
    const datasetColumns = [
      'aggregate_id',
      'tenant_id',
      'owner_id',
      'space_id',
      'commit_time',
    ] as const;
    const base = descriptor();
    const withDatasetSystem = {
      ...base,
      fields: [
        ...base.fields,
        ...datasetColumns.map(path =>
          describedField(path, {
            types: [QueryValueTypes.STRING],
            filter: { operators: [FilterOperator.EQ] },
          }),
        ),
      ],
    };
    const definition = defineView(withDatasetSystem, {
      id: 'orders-dataset',
      source: 'orders-dataset',
      title: 'Orders Dataset',
      fields: Object.fromEntries(datasetColumns.map(path => [path, {}])),
    });

    expect(definition.described?.findings ?? []).toEqual([]);
    expect(
      Object.fromEntries(
        definition.fields.map(field => [field.name, say(field.label, en)]),
      ),
    ).toEqual({
      aggregate_id: 'Aggregate ID',
      tenant_id: 'Tenant ID',
      owner_id: 'Owner ID',
      space_id: 'Space ID',
      commit_time: 'Committed at',
    });
    expect(
      Object.fromEntries(
        definition.fields.map(field => [field.name, say(field.label, zhCN)]),
      ),
    ).toEqual({
      aggregate_id: '聚合 ID',
      tenant_id: '租户 ID',
      owner_id: '所有者 ID',
      space_id: '空间 ID',
      commit_time: '提交时间',
    });

    const overridden = defineView(withDatasetSystem, {
      id: 'orders-dataset',
      source: 'orders-dataset',
      title: 'Orders Dataset',
      fields: { commit_time: 'Event Commit Time' },
    });
    expect(overridden.fields[0].label).toBe('Event Commit Time');
  });

  it('sorts where the path sorts, unless the host says not', () => {
    const { fields, described } = define({
      fields: {
        id: 'Order',
        amount: { label: 'Amount', sortable: false },
        noted: { label: 'Noted', sortable: true },
      },
    });
    expect(fields.map(field => field.sortable)).toEqual([
      true,
      undefined,
      undefined,
    ]);
    expect(codes(described?.findings ?? [])).toEqual([
      'definition.field.sort-wider',
    ]);
  });

  it('takes a subset of the path’s operators and summaries, and refuses more', () => {
    const narrow = descriptor();
    narrow.fields = narrow.fields.map(field =>
      field.path === 'amount'
        ? {
            ...field,
            filter: {
              operators: [
                ComparisonOperator.EQ,
                ComparisonOperator.GT,
              ] as never,
            },
            aggregate: {
              ...field.aggregate!,
              functions: [AggregationFunction.SUM],
            },
          }
        : field,
    );
    const definition = defineView(narrow, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: {
        amount: {
          label: 'Amount',
          operators: [FilterOperator.EQ, FilterOperator.LT],
          summary: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
      },
    });
    expect(definition.fields[0].operators).toEqual([
      ComparisonOperator.EQ,
      ComparisonOperator.LT,
    ]);
    expect(definition.described?.findings).toEqual([
      expect.objectContaining({
        code: 'definition.field.operator-wider',
        params: { field: 'amount', operator: FilterOperator.LT },
      }),
      expect.objectContaining({
        code: 'definition.field.summary-wider',
        params: { field: 'amount', fn: AggregationFunction.AVG },
      }),
    ]);
  });

  it('drops host operators on a path the snapshot marks not comparable (#9904)', () => {
    const definition = define({
      fields: {
        secret: {
          label: 'Secret',
          operators: [FilterOperator.EQ, FilterOperator.IN],
        },
      },
    });
    expect(definition.fields[0].operators).toEqual([]);
    expect(definition.described?.findings).toEqual([
      expect.objectContaining({
        code: 'definition.field.operator-wider',
        params: { field: 'secret', operator: FilterOperator.EQ },
        severity: 'warning',
      }),
      expect.objectContaining({
        code: 'definition.field.operator-wider',
        params: { field: 'secret', operator: FilterOperator.IN },
        severity: 'warning',
      }),
    ]);

    // Even if a snapshot erroneously lists operators alongside comparable: false.
    const inconsistent = descriptor();
    inconsistent.fields = inconsistent.fields.map(field =>
      field.path === 'secret'
        ? { ...field, filter: { operators: [ComparisonOperator.EQ] as never } }
        : field,
    );
    const stripped = defineView(inconsistent, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: {
        secret: { label: 'Secret', operators: [FilterOperator.EQ] },
      },
    });
    expect(stripped.fields[0].operators).toEqual([]);
    expect(stripped.described?.findings).toContainEqual(
      expect.objectContaining({
        code: 'definition.field.operator-wider',
        params: { field: 'secret', operator: FilterOperator.EQ },
      }),
    );
  });

  it('leaves out a path the descriptor lacks, and says so', () => {
    const definition = define({ fields: { id: 'Order', gone: 'Gone' } });
    expect(definition.fields.map(field => field.name)).toEqual(['id']);
    expect(definition.described?.findings).toEqual([
      expect.objectContaining({
        code: 'definition.field.undescribed',
        params: { field: 'gone' },
        severity: 'error',
      }),
    ]);
  });

  it('keeps a deprecated path with a reason, and warns without one', () => {
    expect(
      codes(define({ fields: { legacy: 'Legacy' } }).described?.findings ?? []),
    ).toEqual(['definition.field.deprecated']);
    const kept = define({
      fields: { legacy: { label: 'Legacy', deprecated: { message: 'old' } } },
    });
    expect(kept.described?.findings).toEqual([]);
    expect(kept.fields[0].deprecated).toEqual({ message: 'old' });
  });

  it('keeps a sensitive value out of analyses, and a confidential one out of every comparison', () => {
    const definition = define({
      fields: { id: 'Order', email: 'Email', secret: 'Secret' },
    });
    const [, email, secret] = definition.fields;
    expect(email.operators).toBeUndefined();
    expect(secret.operators).toEqual([]);
    expect(secret.sortable).toBeUndefined();
    expect(definition.analysis?.fields.map(field => field.field)).toEqual([
      'id',
    ]);
  });

  it('builds an array’s entries nested, matched by entry, and aggregated over', () => {
    const definition = define({
      fields: {
        lines: {
          label: 'Lines',
          elements: { sku: 'SKU', qty: 'Quantity' },
          elementTitle: 'sku',
        },
      },
    });
    const [lines] = definition.fields;
    expect(lines.kind).toBe('elementMatch');
    expect(lines.elementTitle).toBe('sku');
    expect(lines.elements?.map(field => [field.name, field.kind])).toEqual([
      ['sku', 'string'],
      ['qty', 'number'],
    ]);
    // An entry's field orders nothing on its own.
    expect(lines.elements?.some(field => field.sortable)).toBe(false);
    expect(definition.analysis?.elements).toEqual([
      expect.objectContaining({
        path: 'lines',
        aggregations: [
          expect.objectContaining({ field: 'sku' }),
          expect.objectContaining({ field: 'qty' }),
        ],
      }),
    ]);
    const matched = define({
      fields: {
        lines: { operators: [FilterOperator.ELEMENT_MATCH], elements: {} },
      },
    });
    expect(codes(matched.described?.findings ?? [])).toEqual([
      'definition.field.unlabelled',
    ]);
  });

  it('refuses sortable: true on an array entry’s field with its full path (#10671)', () => {
    const definition = define({
      fields: {
        lines: {
          label: 'Lines',
          elements: {
            sku: { label: 'SKU', sortable: true },
            qty: { label: 'Quantity', sortable: false },
          },
        },
      },
    });
    const [lines] = definition.fields;
    expect(lines.elements?.some(field => field.sortable)).toBe(false);
    expect(definition.described?.findings).toContainEqual(
      expect.objectContaining({
        code: 'definition.field.sort-wider',
        severity: 'warning',
        params: { field: 'lines.sku' },
      }),
    );
    expect(definition.described?.findings).toHaveLength(1);
    expect(definition.described?.open?.sort).toEqual([]);
  });

  it('writes a search box over paths the descriptor has', () => {
    const definition = define({
      fields: {
        keyword: { label: 'Search', search: { fields: ['id', 'nope'] } },
      },
    });
    expect(definition.fields[0]).toMatchObject({
      name: 'keyword',
      label: 'Search',
      kind: 'search',
      searchFields: ['id', 'nope'],
    });
    expect(codes(definition.described?.findings ?? [])).toEqual([
      'definition.field.undescribed',
    ]);
  });

  it('takes records from the descriptor: its identity, paged, as a table', () => {
    expect(define().record).toEqual({
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table'],
    });
    expect(define({ record: false }).record).toBeUndefined();
    const cursorOnly = descriptor();
    cursorOnly.record = {
      ...cursorOnly.record,
      paging: [PagingMode.CURSOR] as never,
    };
    const definition = defineView(cursorOnly, {
      id: 'orders',
      source: 'orders',
      title: 'Orders',
      fields: { id: 'Order' },
      record: { paging: 'paged' },
    });
    expect(codes(definition.described?.findings ?? [])).toEqual([
      'definition.record.paging-wider',
    ]);
  });

  it('analyses a moment by the calendar, earliest and latest, and narrows as asked', () => {
    const definition = define({
      fields: {
        createdAt: {
          label: 'Created',
          analysis: { dateUnits: [AggregationDateUnit.DAY] },
        },
        amount: {
          label: 'Amount',
          analysis: { groups: [AggregationGroupType.TERMS, 'NOPE' as never] },
        },
        id: { label: 'Order', analysis: false },
      },
      analysis: { having: false },
    });
    const [createdAt, amount] = definition.analysis?.fields ?? [];
    expect(createdAt).toMatchObject({
      field: 'createdAt',
      groups: [
        AggregationGroupType.DATE_HISTOGRAM,
        AggregationGroupType.DATE_PART,
      ],
      functions: [AggregationFunction.MIN, AggregationFunction.MAX],
      dateUnits: [AggregationDateUnit.DAY],
    });
    expect(amount.groups).toEqual([AggregationGroupType.TERMS]);
    expect(definition.analysis?.fields).toHaveLength(2);
    expect(definition.analysis?.having).toBeUndefined();
    expect(definition.analysis?.count).toBe(true);
    expect(definition.described?.findings).toEqual([
      expect.objectContaining({
        code: 'definition.field.analysis-wider',
        params: { field: 'amount', what: 'NOPE' },
      }),
    ]);
    expect(define({ analysis: false }).analysis).toBeUndefined();
  });

  it('groups elements by a root field where the descriptor offers it', () => {
    const fields = { createdAt: 'Created' };
    // A server before 9.9 does not offer it.
    expect(define({ fields }).analysis).not.toHaveProperty('rootGroups');
    const offering = (analysis?: DefineViewSpec['analysis']) => {
      const offered = descriptor();
      offered.analysis.rootGroups = true;
      return defineView(offered, {
        id: 'orders',
        source: 'orders',
        title: 'Orders',
        fields,
        ...(analysis === undefined ? {} : { analysis }),
      });
    };
    expect(offering().analysis?.rootGroups).toBe(true);
    const disabled = offering({ rootGroups: false });
    expect(disabled.analysis?.rootGroups).toBe(false);
    const withRootGroups = descriptor();
    withRootGroups.analysis.rootGroups = true;
    const narrowed = narrowDefinition(
      disabled,
      withRootGroups,
      builtinFieldKindRegistry,
    ).definition;
    expect(narrowed.analysis).not.toHaveProperty('rootGroups');
  });

  it('keeps that the source hides small groups, for one that describes nothing at run time (#10806)', () => {
    const over = (hidesGroups?: boolean) => {
      const offered = descriptor();
      if (hidesGroups !== undefined) offered.analysis.hidesGroups = hidesGroups;
      return defineView(offered, {
        id: 'orders',
        source: 'orders',
        title: 'Orders',
        fields: { createdAt: 'Created' },
      });
    };
    expect(over(true).analysis?.hidesGroups).toBe(true);
    for (const none of [undefined, false])
      expect(over(none).analysis).not.toHaveProperty('hidesGroups');
    // A source that describes itself then has the last word.
    expect(
      narrowDefinition(over(true), descriptor(), builtinFieldKindRegistry)
        .definition.analysis,
    ).not.toHaveProperty('hidesGroups');
  });

  it('is admitted with what it found, and its time field checked', () => {
    const definition = define({
      fields: { id: 'Order', gone: 'Gone', createdAt: 'Created' },
      timeField: 'createdAt',
    });
    expect(definition.timeField).toBe('createdAt');
    expect(
      codes(validateDefinition(definition, builtinFieldKindRegistry)),
    ).toEqual(['definition.field.undescribed']);
    expect(
      codes(
        validateDefinition(
          define({
            fields: { id: 'Order' },
            timeField: 'id',
            views: [
              {
                id: 'all',
                title: 'All',
                timeField: 'gone',
                config: recordConfig(),
              },
            ],
          }),
          builtinFieldKindRegistry,
        ),
      ).filter(code => code.startsWith('definition.timeField')),
    ).toEqual([
      'definition.timeField.not-time',
      'definition.timeField.unknown',
    ]);
  });
});
