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
  AggregationMetricType,
  FilterOperator,
  MAX_CURSOR_SORT_FIELDS,
  SortDirection,
  AggregationFunction,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileRecord,
  DEFAULT_RUNTIME_LIMITS,
  defaultRecordConfig,
  projectRecord,
  validateRecord,
  type DataViewDefinition,
  type Issue,
  type RecordSort,
  type RecordViewConfig,
} from '../src/index.js';
import { compileSummaries, FIRST_PAGE } from '../src/record/compile.js';
import { maxSortFields } from '../src/record/validate.js';
import { recordCapabilityOf } from '../src/record/defaults.js';
import { recordValue } from '../src/record/project.js';
import { summaryAlias } from '../src/record/summaryAlias.js';

const context = { now: new Date('2026-09-16T10:30:00.000Z'), timeZone: 'UTC' };

function definition(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  return {
    id: 'orders',
    title: 'Orders',
    kind: 'data',
    source: 'orders',
    fields: [
      { name: 'id', label: 'Order', kind: 'string', sortable: true },
      {
        name: 'amount',
        label: 'Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM, AggregationFunction.AVG],
        numberFormat: { style: 'currency', currency: 'CNY' },
      },
      { name: 'warehouse', label: 'Warehouse', kind: 'string', cell: 'status' },
      {
        name: 'createdAt',
        label: 'Created',
        kind: 'datetime',
        sortable: true,
        // A date carries its earliest and its latest, and no maths.
        summary: [AggregationFunction.MIN, AggregationFunction.MAX],
      },
    ],
    record: { rowKey: 'id', paging: 'paged', layouts: ['table', 'card'] },
    ...overrides,
  };
}

function config(overrides: Partial<RecordViewConfig> = {}): RecordViewConfig {
  return {
    filter: { op: 'and', children: [] },
    filterMode: 'simple',
    refresh: { interval: null },
    kind: 'record',
    sort: [],
    pageSize: 20,
    layout: 'table',
    table: { columns: [{ field: 'id' }, { field: 'amount' }] },
    card: { title: 'id', fields: ['amount'] },
    ...overrides,
  };
}

const codes = (issues: Issue[]) =>
  issues.filter(i => i.severity === 'error').map(i => i.code);

describe('defaultRecordConfig', () => {
  /** How many columns a first view shows is the engine's to say, not a constant's. */
  it("takes the first view's column count from the limits", () => {
    const built = defaultRecordConfig(definition(), {
      ...DEFAULT_RUNTIME_LIMITS,
      defaultColumns: 2,
      defaultPageSize: 25,
    });
    expect(built.table.columns).toHaveLength(2);
    expect(built.pageSize).toBe(25);
  });

  it('builds a complete config from the declared capability', () => {
    const built = defaultRecordConfig(definition());
    expect(built).toMatchObject({
      kind: 'record',
      layout: 'table',
      pageSize: 20,
      card: { title: 'id' },
    });
    expect(built.table.columns.map(column => column.field)).toEqual([
      'id',
      'amount',
      'warehouse',
      'createdAt',
    ]);
    expect(
      validateRecord(definition(), built, builtinFieldKindRegistry),
    ).toEqual([]);
  });

  /** A view that opens as cards starts on whole rows. */
  it('starts a card view on the card ladder', () => {
    const cards = definition({
      record: { rowKey: 'id', paging: 'paged', layouts: ['card', 'table'] },
    });
    expect(defaultRecordConfig(cards)).toMatchObject({
      layout: 'card',
      pageSize: 24,
    });
    // A size the definition names is its own, whatever the layout.
    const named = definition({
      record: {
        rowKey: 'id',
        paging: 'paged',
        layouts: ['card'],
        defaults: { pageSize: 30 },
      },
    });
    expect(defaultRecordConfig(named).pageSize).toBe(30);
  });

  it('prefers the definition defaults and stays inside the page limit', () => {
    const def = definition({
      record: {
        rowKey: 'id',
        paging: 'cursor',
        layouts: ['card'],
        defaults: {
          pageSize: 1000,
          layout: 'card',
          sort: [{ field: 'createdAt', direction: SortDirection.DESC }],
        },
      },
    });
    const built = defaultRecordConfig(def);
    expect(built.layout).toBe('card');
    expect(built.pageSize).toBe(DEFAULT_RUNTIME_LIMITS.maxPageSize);
    expect(built.sort).toEqual([
      { field: 'createdAt', direction: SortDirection.DESC },
    ]);
  });

  it('refuses a definition without the capability it needs', () => {
    const def = definition({ record: undefined });
    expect(() => defaultRecordConfig(def)).toThrow(/no record capability/);
    expect(recordCapabilityOf(def)).toBeUndefined();
    expect(
      recordCapabilityOf({ id: 'd', title: 'D', kind: 'dashboard' }),
    ).toBeUndefined();
  });
});

describe('validateRecord', () => {
  it('admits a config that matches its definition', () => {
    expect(
      validateRecord(definition(), config(), builtinFieldKindRegistry),
    ).toEqual([]);
  });

  it('reports a layout the capability does not offer', () => {
    const def = definition({
      record: { rowKey: 'id', paging: 'paged', layouts: ['table'] },
    });
    expect(
      codes(
        validateRecord(
          def,
          config({ layout: 'card' }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.layout.unsupported']);
  });

  it('bounds the page size', () => {
    expect(
      codes(
        validateRecord(
          definition(),
          config({ pageSize: 0 }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.pageSize.not-positive']);
    expect(
      codes(
        validateRecord(
          definition(),
          config({ pageSize: 5000 }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.pageSize.too-large']);
  });

  it('sorts only by fields the definition marks sortable', () => {
    expect(
      codes(
        validateRecord(
          definition(),
          config({ sort: [{ field: 'amount', direction: SortDirection.ASC }] }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.sort.not-sortable']);

    expect(
      codes(
        validateRecord(
          definition(),
          config({ sort: [{ field: 'gone', direction: SortDirection.ASC }] }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.field.unknown']);
  });

  /**
   * The shape check asks a sort entry for a `field` and nothing else, so a
   * stored config may name a direction of `up`, or none at all. Said here it
   * is a finding like any other and the draft stays in the error state; left
   * unsaid it reached the sort editor as a key into a wording table and took
   * the whole workbench down with it.
   */
  it('reports a sort direction that reads as neither way round', () => {
    const bad = [
      { field: 'createdAt', direction: 'up' },
      { field: 'amount' },
    ] as unknown as RecordSort[];

    const issues = validateRecord(
      definition(),
      config({ sort: bad }),
      builtinFieldKindRegistry,
    );

    expect(codes(issues)).toEqual([
      'record.sort.direction-invalid',
      'record.sort.direction-invalid',
      'record.sort.not-sortable',
    ]);
    expect(issues[0].path).toEqual(['sort', 0, 'direction']);
    expect(issues[0].params).toEqual({ field: 'createdAt' });
  });

  it('reports values that cannot be turned into text without throwing (#10543)', () => {
    const unstringifiable = { toString: 1, valueOf: 1 };
    const issues = validateRecord(
      definition(),
      config({
        layout: unstringifiable as never,
        sort: [
          {
            field: 'createdAt',
            direction: unstringifiable,
          } as unknown as RecordSort,
        ],
        table: {
          columns: [
            {
              field: 'id',
              pinned: unstringifiable as never,
              width: unstringifiable as never,
              hidden: unstringifiable as never,
            },
          ],
        },
      }),
      builtinFieldKindRegistry,
    );

    expect(codes(issues)).toEqual([
      'record.layout.unsupported',
      'record.sort.direction-invalid',
      'record.column.pin-invalid',
      'record.column.width-invalid',
      'record.column.hidden-invalid',
    ]);
    expect(issues[1].params).toEqual({ field: 'createdAt' });
  });

  it('bounds the sort fields of a cursor source with the Wow limit', () => {
    const def = definition({
      record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
    });
    // The ceiling a control has to stop at is this one: `maxSortFields` is
    // exported so the two cannot drift into disagreeing. The row key the
    // query ends on takes one of Wow's slots, so a full user sort is one
    // short of the limit.
    expect(maxSortFields(def)).toBe(MAX_CURSOR_SORT_FIELDS - 1);
    expect(maxSortFields(definition())).toBe(definition().fields.length);
    const sort = Array.from({ length: MAX_CURSOR_SORT_FIELDS }, () => ({
      field: 'createdAt',
      direction: SortDirection.ASC,
    }));
    expect(
      codes(validateRecord(def, config({ sort }), builtinFieldKindRegistry)),
    ).toContain('record.sort.too-many');
  });

  it('reports columns and card fields that no longer exist', () => {
    const issues = validateRecord(
      definition(),
      config({
        table: { columns: [{ field: 'gone' }] },
        card: { title: 'missing', fields: ['amount', 'other'], image: 'nope' },
      }),
      builtinFieldKindRegistry,
    );
    expect(codes(issues)).toEqual([
      'record.field.unknown',
      'record.field.unknown',
      'record.field.unknown',
      'record.field.unknown',
    ]);
    expect(issues[0].path).toEqual(['table', 'columns', 0, 'field']);
  });

  it('refuses a column, a sort field and a summary cell listed twice', () => {
    const issues = validateRecord(
      definition(),
      config({
        sort: [
          { field: 'createdAt', direction: SortDirection.ASC },
          { field: 'createdAt', direction: SortDirection.DESC },
        ],
        table: { columns: [{ field: 'id' }, { field: 'id' }] },
        summaries: [
          { field: 'amount', function: AggregationFunction.SUM },
          { field: 'amount', function: AggregationFunction.SUM },
        ],
      }),
      builtinFieldKindRegistry,
    );
    expect(codes(issues)).toEqual([
      'record.sort.duplicate',
      'record.column.duplicate',
      'record.summary.duplicate',
    ]);
    // Reported at the repeat, so the first entry is the one that stands.
    expect(issues.map(found => found.path)).toEqual([
      ['sort', 1, 'field'],
      ['table', 'columns', 1, 'field'],
      ['summaries', 1],
    ]);
  });

  it('refuses a field-less kind on a card as well as in a column', () => {
    const def = definition({
      fields: [
        ...definition().fields,
        { name: 'q', label: 'Search', kind: 'search' },
      ],
    });
    expect(
      codes(
        validateRecord(
          def,
          config({ card: { title: 'q', fields: ['q'] } }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.field.not-a-column', 'record.field.not-a-column']);
  });

  it('allows only the summary functions the field declares', () => {
    expect(
      codes(
        validateRecord(
          definition(),
          config({
            summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
          }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual([]);
    expect(
      codes(
        validateRecord(
          definition(),
          config({
            summaries: [{ field: 'amount', function: AggregationFunction.MAX }],
          }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.summary.unsupported']);
    expect(
      codes(
        validateRecord(
          definition(),
          config({
            summaries: [{ field: 'gone', function: AggregationFunction.SUM }],
          }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.field.unknown']);
  });

  it('checks the shared config base too', () => {
    expect(
      codes(
        validateRecord(
          definition(),
          config({ refresh: { interval: 1 } }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['config.refresh.too-short']);
    expect(
      codes(
        validateRecord(
          definition(),
          config({ refresh: { interval: 999_999 } }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['config.refresh.too-long']);
    expect(
      codes(
        validateRecord(
          definition(),
          config({ refresh: { interval: 1.5 } }),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['config.refresh.not-an-integer']);

    // An OR tree still runs; only the simple editor cannot show it.
    const advanced = validateRecord(
      definition(),
      config({
        filter: {
          op: 'or',
          children: [{ field: 'id', operator: FilterOperator.EQ, value: 'A' }],
        },
      }),
      builtinFieldKindRegistry,
    );
    expect(codes(advanced)).toEqual([]);
    expect(advanced.map(i => i.code)).toEqual(['config.filterMode.not-simple']);
  });

  it('reports a definition without the record capability', () => {
    expect(
      codes(
        validateRecord(
          definition({ record: undefined }),
          config(),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual(['record.capability.missing']);
  });
});

/**
 * A config arrives from a store, so the rules cannot read `sort`, `table`,
 * `card` or `summaries` as the shapes the type promises until something has
 * asked. Each missing or unreadable part is an Issue at its path.
 */
describe('a record config that lost its shape', () => {
  const shaped = (overrides: Record<string, unknown>) =>
    validateRecord(
      definition(),
      { ...config(), ...overrides } as RecordViewConfig,
      builtinFieldKindRegistry,
    );

  it.each([
    ['sort is not a list', { sort: 'id' }, 'record.sort.invalid', ['sort']],
    [
      'a sort entry is null',
      { sort: [null] },
      'record.sort.invalid',
      ['sort', 0],
    ],
    [
      'a sort entry names no field',
      { sort: [{ direction: SortDirection.ASC }] },
      'record.sort.invalid',
      ['sort', 0],
    ],
    [
      'table is absent',
      { table: undefined },
      'record.table.invalid',
      ['table'],
    ],
    ['table is null', { table: null }, 'record.table.invalid', ['table']],
    [
      'table has no columns',
      { table: {} },
      'record.table.invalid',
      ['table', 'columns'],
    ],
    [
      'a column is null',
      { table: { columns: [null] } },
      'record.table.invalid',
      ['table', 'columns', 0],
    ],
    [
      'a column names no field',
      { table: { columns: [{ width: 1 }] } },
      'record.table.invalid',
      ['table', 'columns', 0],
    ],
    ['card is absent', { card: undefined }, 'record.card.invalid', ['card']],
    [
      'card has no fields',
      { card: { title: 'id' } },
      'record.card.invalid',
      ['card', 'fields'],
    ],
    [
      'card has no title',
      { card: { fields: [] } },
      'record.card.invalid',
      ['card', 'title'],
    ],
    [
      'a card field is not a name',
      { card: { title: 'id', fields: [5] } },
      'record.card.invalid',
      ['card', 'fields', 0],
    ],
    [
      'summaries is not a list',
      { summaries: {} },
      'record.summaries.invalid',
      ['summaries'],
    ],
    [
      'a summary is null',
      { summaries: [null] },
      'record.summaries.invalid',
      ['summaries', 0],
    ],
    [
      'a summary names no function',
      { summaries: [{ field: 'amount' }] },
      'record.summaries.invalid',
      ['summaries', 0],
    ],
  ])('reports that %s instead of throwing', (_name, overrides, code, path) => {
    expect(shaped(overrides)).toEqual([{ code, severity: 'error', path }]);
  });

  it('reports a page size or layout of the wrong type by the existing rule', () => {
    expect(codes(shaped({ pageSize: '20' }))).toEqual([
      'record.pageSize.not-positive',
    ]);
    expect(shaped({ layout: null })).toEqual([
      {
        code: 'record.layout.unsupported',
        severity: 'error',
        path: ['layout'],
        params: { layout: 'null' },
      },
    ]);
  });

  it('reports a config that is not an object at all', () => {
    for (const broken of [null, undefined, 5, []])
      expect(
        validateRecord(definition(), broken as never, builtinFieldKindRegistry),
      ).toEqual([{ code: 'config.invalid', severity: 'error', path: [] }]);
  });

  it('keeps the shared findings and stops before the rules that read through the shape', () => {
    const found = shaped({
      refresh: undefined,
      sort: null,
      table: { columns: [{ field: 'gone' }] },
    });
    expect(found.map(i => i.code)).toEqual([
      'config.refresh.missing',
      'record.sort.invalid',
    ]);
  });
});

describe('compileRecord', () => {
  it('compiles a paged query that starts at page one', () => {
    const query = compileRecord(
      definition(),
      config({ sort: [{ field: 'createdAt', direction: SortDirection.DESC }] }),
      { kinds: builtinFieldKindRegistry, context, page: FIRST_PAGE.paged },
    );
    expect(query).toMatchObject({
      filter: { op: FilterOperator.MATCH_ALL },
      sort: [
        { field: 'createdAt', direction: SortDirection.DESC },
        { field: 'id', direction: SortDirection.DESC },
      ],
      pagination: { index: 1, size: 20 },
    });
  });

  const cursorDefinition = () =>
    definition({
      record: { rowKey: 'id', paging: 'cursor', layouts: ['table'] },
    });

  it('compiles a cursor query whose first page is a null cursor', () => {
    const query = compileRecord(cursorDefinition(), config(), {
      kinds: builtinFieldKindRegistry,
      context,
      page: FIRST_PAGE.cursor,
    });
    expect(query).toMatchObject({ size: 20, cursor: null });

    const next = compileRecord(cursorDefinition(), config(), {
      kinds: builtinFieldKindRegistry,
      context,
      page: { cursor: 'c1' },
    });
    expect(next).toMatchObject({ cursor: 'c1' });
  });

  it('takes the paging mode from the capability, not from the target', () => {
    // A cursor target against a paged source used to compile a cursor query
    // the source cannot answer, silently; the mode is the definition's.
    expect(() =>
      compileRecord(definition(), config(), {
        kinds: builtinFieldKindRegistry,
        context,
        page: FIRST_PAGE.cursor,
      }),
    ).toThrow(/pages by index/);
    expect(() =>
      compileRecord(cursorDefinition(), config(), {
        kinds: builtinFieldKindRegistry,
        context,
        page: FIRST_PAGE.paged,
      }),
    ).toThrow(/pages by cursor/);
    expect(() =>
      compileRecord(definition({ record: undefined }), config(), {
        kinds: builtinFieldKindRegistry,
        context,
        page: FIRST_PAGE.paged,
      }),
    ).toThrow(/no record capability/);
  });

  it('carries the applied filter into the query', () => {
    const query = compileRecord(
      definition(),
      config({
        filter: {
          op: 'and',
          children: [{ field: 'id', operator: FilterOperator.EQ, value: 'A1' }],
        },
      }),
      { kinds: builtinFieldKindRegistry, context, page: { index: 2 } },
    );
    expect(query).toMatchObject({
      filter: { op: FilterOperator.EQ, field: 'id', value: 'A1' },
      pagination: { index: 2 },
    });
  });
});

describe('compileSummaries', () => {
  it('returns null when the config asks for none', () => {
    expect(
      compileSummaries(
        definition(),
        config(),
        builtinFieldKindRegistry,
        context,
      ),
    ).toBeNull();
  });

  it('builds one ungrouped aggregation with an alias per cell', () => {
    const query = compileSummaries(
      definition(),
      config({
        summaries: [
          { field: 'amount', function: AggregationFunction.SUM },
          { field: 'amount', function: AggregationFunction.AVG },
          { field: 'id', function: AggregationMetricType.COUNT },
        ],
      }),
      builtinFieldKindRegistry,
      context,
    );
    expect(query?.groupBy).toBeUndefined();
    expect(query?.metrics.map(metric => metric.alias)).toEqual([
      'amount_sum',
      'amount_avg',
      'id_count',
    ]);
    expect(query?.metrics[2].type).toBe(AggregationMetricType.COUNT);
  });

  it('keeps an alias to a single segment, without merging two fields', () => {
    expect(summaryAlias('address.city', AggregationFunction.MAX)).toBe(
      'address_city_max',
    );
    // `a.b` and `a_b` are two fields, so they must not share one alias: the
    // second cell would otherwise read back the first one's number.
    expect(summaryAlias('address_city', AggregationFunction.MAX)).toBe(
      'address__city_max',
    );
  });
});

describe('recordValue', () => {
  const record = {
    note: null,
    customer: { city: 'Hangzhou', region: null },
  };

  it('reads a field by its path', () => {
    expect(recordValue(record, 'customer.city')).toBe('Hangzhou');
  });

  // A renderer may show "none" for a null the backend sent and nothing at all
  // for a field that is absent, so the two must not collapse into one.
  it('keeps a null the record holds, at the root or at the end of a path', () => {
    expect(recordValue(record, 'note')).toBeNull();
    expect(recordValue(record, 'customer.region')).toBeNull();
  });

  it('is undefined only where the path is not there', () => {
    expect(recordValue(record, 'customer.street')).toBeUndefined();
    expect(recordValue(record, 'note.text')).toBeUndefined();
  });
});

describe('projectRecord', () => {
  const rows = [
    { id: 'A1', amount: 10, warehouse: 'SH' },
    { id: 'A2', amount: 30, warehouse: 'BJ' },
  ];

  it("carries an enum field's choices on its column, for a cell to name", () => {
    const options = [{ value: 'SH', label: 'Shanghai' }];
    const view = projectRecord(
      definition({
        fields: definition().fields.map(field =>
          field.name === 'warehouse'
            ? { ...field, kind: 'enum', options }
            : field,
        ),
      }),
      config({ table: { columns: [{ field: 'warehouse' }] } }),
      { total: 2, exact: true, list: rows },
    );

    expect(view.columns[0]).toMatchObject({ field: 'warehouse', options });
  });

  /**
   * The renderer holds a result, not a definition, so the column carries
   * how an array of objects is read: the title element field, resolved to
   * its name within the element and its reading. A definition naming none
   * carries none, and the cell counts.
   */
  it("carries an array's element title on its column, for a cell to read by", () => {
    const tones = [{ value: 'RETRY_FAILED', label: 'Retry failed' }];
    const body = (elementTitle?: string) => ({
      name: 'body',
      label: 'Events',
      kind: 'elementMatch',
      ...(elementTitle ? { elementTitle } : {}),
      elements: [
        { name: 'name', label: 'Event', kind: 'enum', options: tones },
        { name: 'revision', label: 'Revision', kind: 'number' },
      ],
    });
    const column = (elementTitle?: string) =>
      projectRecord(
        definition({ fields: [...definition().fields, body(elementTitle)] }),
        config({ table: { columns: [{ field: 'body' }] } }),
        { total: 0, exact: true, list: [] },
      ).columns[0];

    expect(column('name').elementTitle).toEqual({
      name: 'name',
      kind: 'enum',
      cell: 'enum',
      options: tones,
    });
    expect(column()).not.toHaveProperty('elementTitle');
  });

  it('resolves column semantics and the row key', () => {
    const view = projectRecord(definition(), config(), {
      total: 2,
      exact: true,
      list: rows,
    });
    expect(view.columns).toEqual([
      {
        field: 'id',
        label: 'Order',
        kind: 'string',
        cell: 'string',
        width: undefined,
        // The row key is held on the left whatever the config says: it is
        // the column that says which record a row is, so it is the one that
        // has to stay in view while the rest scrolls sideways — and the one
        // marked `primary`, so the narrow-screen cap knows the single pin it
        // may never take back (D17-4).
        pinned: 'left',
        primary: true,
        sortable: true,
        numberFormat: undefined,
      },
      {
        field: 'amount',
        label: 'Amount',
        kind: 'number',
        cell: 'number',
        width: undefined,
        // And the last column is held on the right for the same kind of
        // reason (D13): both ends of the table stay put, so it has a frame
        // a reader can see rather than two edges that drift. That is the
        // only pinning the right side has (D19), so a host's action column
        // can simply take the place (`ui/record/columns.ts`).
        pinned: 'right',
        sortable: false,
        numberFormat: { style: 'currency', currency: 'CNY' },
      },
    ]);
    expect(view.rows.map(row => row.key)).toEqual(['A1', 'A2']);
    expect(view.paging).toMatchObject({
      mode: 'paged',
      index: 1,
      total: 2,
      pages: 1,
      hasNext: false,
    });
  });

  /**
   * A definition's row key is not a preference, so the config is left alone
   * and the projection answers with the pinning the table must honour —
   * which is also what the column settings show, disabled.
   */
  it('holds the row key on the left, whatever the config asks for', () => {
    const view = projectRecord(
      definition(),
      config({
        // `pinned: false` is a value only a store can hold: the member is
        // written or left out (B8).
        table: { columns: [{ field: 'id', pinned: false }] },
      } as unknown as Partial<RecordViewConfig>),
      { total: 0, exact: true, list: [] },
    );

    expect(view.columns[0]).toMatchObject({ field: 'id', pinned: 'left' });
  });

  /**
   * A pinning is one yes-or-no (D19), so a stored `'left'`, `'top'` or `3`
   * is not one: the projection says "not pinned" rather than a side it would
   * then try to stick the column to, and the finding names the value so the
   * toggle that writes the member properly is known to be the repair — the
   * treatment `width` and `hidden` get, for the same reason.
   */
  it('reports a pinning that is not a yes-or-no, and projects it as none', () => {
    const config_ = config({
      table: {
        columns: [{ field: 'amount', pinned: 'left' }, { field: 'warehouse' }],
      },
    } as unknown as Partial<RecordViewConfig>);

    const issues = validateRecord(
      definition(),
      config_,
      builtinFieldKindRegistry,
    );
    expect(codes(issues)).toEqual(['record.column.pin-invalid']);
    expect(issues[0].path).toEqual(['table', 'columns', 0, 'pinned']);

    expect(
      projectRecord(definition(), config_, { total: 0, exact: true, list: [] })
        .columns[0].pinned,
    ).toBeUndefined();
  });

  /**
   * The two ends included. Their *pinning* is none of the config's business
   * — the row key is held left and the last column right whatever is stored
   * — but whether the member can be read is a question about the member,
   * and a config the draft cannot read is one the next edit of any column
   * quietly repairs (`recordColumns`). Nothing on screen has to be able to
   * change a value for it to be worth saying that it cannot be read.
   */
  it('reports an unreadable pinning on the two ends as well', () => {
    const config_ = config({
      table: {
        columns: [
          { field: 'id', pinned: 'right' },
          { field: 'amount' },
          { field: 'warehouse', pinned: 0 },
        ],
      },
    } as unknown as Partial<RecordViewConfig>);

    expect(
      codes(validateRecord(definition(), config_, builtinFieldKindRegistry)),
    ).toEqual(['record.column.pin-invalid', 'record.column.pin-invalid']);

    const view = projectRecord(definition(), config_, {
      total: 0,
      exact: true,
      list: [],
    });
    expect(view.columns.map(column => column.pinned)).toEqual([
      'left',
      undefined,
      'right',
    ]);
  });

  /**
   * `pinned: false` is a pinning — the one that says "no". No writer here
   * writes it, which is what `pinned?: true` says (B8), but a stored config
   * may hold it and it means what leaving the member out means, so it is
   * admitted rather than reported.
   */
  it('admits a pinning written out as false', () => {
    expect(
      codes(
        validateRecord(
          definition(),
          config({
            table: {
              columns: [{ field: 'id' }, { field: 'amount', pinned: false }],
            },
          } as unknown as Partial<RecordViewConfig>),
          builtinFieldKindRegistry,
        ),
      ),
    ).toEqual([]);
  });

  /**
   * A table of one column is that column at both ends, and the row key wins:
   * it is the column that says which record a row is, and an end that is
   * held on both sides is held on neither.
   */
  it('leaves a lone row key on the left rather than making it the end', () => {
    const view = projectRecord(
      definition(),
      config({ table: { columns: [{ field: 'id' }] } }),
      { total: 0, exact: true, list: [] },
    );

    expect(view.columns.map(column => column.pinned)).toEqual(['left']);
  });

  /**
   * A column the user switched off keeps its entry — that is its place in
   * the order, which is the whole point of the member (D17-8) — and the
   * table simply does not draw it. So it is not a column, not a cell in an
   * export, and not the end the right edge holds.
   */
  describe('a column switched off', () => {
    const hidden = config({
      table: {
        columns: [
          { field: 'id' },
          { field: 'amount', hidden: true },
          { field: 'warehouse' },
        ],
      },
    });

    it('is left out of the columns, and the rest keep their order', () => {
      const view = projectRecord(definition(), hidden, {
        total: 0,
        exact: true,
        list: [],
      });

      expect(view.columns.map(column => column.field)).toEqual([
        'id',
        'warehouse',
      ]);
      // The config still says where it will come back to.
      expect(hidden.table.columns.map(column => column.field)).toEqual([
        'id',
        'amount',
        'warehouse',
      ]);
    });

    /** D13's last column is the last one *drawn*. */
    it('is never the end the table is held by', () => {
      const view = projectRecord(definition(), hidden, {
        total: 0,
        exact: true,
        list: [],
      });

      expect(view.columns.map(column => column.pinned)).toEqual([
        'left',
        'right',
      ]);
      expect(view.columns[1]).toMatchObject({ field: 'warehouse' });
    });

    /** It is a column like any other while it is off; only `hidden` moves. */
    it('is admitted, and so is a config that never heard of the member', () => {
      expect(
        codes(validateRecord(definition(), hidden, builtinFieldKindRegistry)),
      ).toEqual([]);
      expect(
        codes(validateRecord(definition(), config(), builtinFieldKindRegistry)),
      ).toEqual([]);
    });

    /** And the rules that are about the entry itself still reach it. */
    it('is still refused when it names a field that is not there', () => {
      const issues = validateRecord(
        definition(),
        config({
          table: {
            columns: [
              { field: 'id' },
              { field: 'gone', hidden: true },
              { field: 'id', hidden: true },
            ],
          },
        }),
        builtinFieldKindRegistry,
      );

      expect(codes(issues)).toEqual([
        'record.field.unknown',
        'record.column.duplicate',
      ]);
    });

    /**
     * One checkbox writes this member and it has one value. Anything else
     * reads as shown rather than as a guess, and is reported so that the
     * checkbox which writes it properly is known to be the repair — the
     * treatment `pinned` and `width` get, for the same reason.
     */
    it('reports a switch that is not how a column is switched off', () => {
      const config_ = config({
        table: {
          columns: [
            { field: 'id' },
            { field: 'amount', hidden: 'yes' },
            { field: 'warehouse' },
          ],
        },
      } as unknown as Partial<RecordViewConfig>);

      const issues = validateRecord(
        definition(),
        config_,
        builtinFieldKindRegistry,
      );
      expect(codes(issues)).toEqual(['record.column.hidden-invalid']);
      expect(issues[0].path).toEqual(['table', 'columns', 1, 'hidden']);

      // Read as shown in the meantime, so the column is on screen and the
      // checkbox that repairs it is the one the user is looking at.
      expect(
        projectRecord(definition(), config_, {
          total: 0,
          exact: true,
          list: [],
        }).columns.length,
      ).toBe(3);
    });
  });

  /**
   * A column the definition no longer offers is not drawn, so it is not the
   * end either: the end is the last column actually on screen.
   */
  it('passes the end over a column that cannot be drawn', () => {
    const view = projectRecord(
      definition(),
      config({
        table: {
          columns: [{ field: 'id' }, { field: 'amount' }, { field: 'gone' }],
        },
      }),
      { total: 0, exact: true, list: [] },
    );

    expect(view.columns.map(column => column.field)).toEqual(['id', 'amount']);
    expect(view.columns[1].pinned).toBe('right');
  });

  /**
   * A column pinned left that is drawn second covers the one before it, so
   * where the row key goes is decided here, beside its pinning, rather than
   * by whoever wrote the config. The rest keep the order they are in.
   */
  it('leads with the row key, and leaves the rest in their order', () => {
    const view = projectRecord(
      definition(),
      config({
        table: {
          columns: [
            { field: 'amount' },
            { field: 'warehouse' },
            { field: 'id' },
          ],
        },
      }),
      { total: 0, exact: true, list: [] },
    );

    expect(view.columns.map(column => column.field)).toEqual([
      'id',
      'amount',
      'warehouse',
    ]);
  });

  /**
   * `sticky` fixes an element where it already is, so a column pinned in the
   * middle of the table scrolls away like any other: laying the areas out is
   * part of the same rule as pinning them, and it lives where the table
   * reads both.
   */
  it('lays the columns out in the two areas a table draws', () => {
    const view = projectRecord(
      definition(),
      config({
        table: {
          columns: [
            { field: 'amount' },
            { field: 'warehouse' },
            { field: 'id' },
            { field: 'createdAt', pinned: true },
          ],
        },
      }),
      { total: 0, exact: true, list: [] },
    );

    expect(view.columns.map(column => column.field)).toEqual([
      'id',
      'createdAt',
      'amount',
      'warehouse',
    ]);
    // The key leads the held area, the pinned column follows it, and the
    // right edge holds whatever is drawn last (D13).
    expect(view.columns.map(column => column.pinned)).toEqual([
      'left',
      'left',
      undefined,
      'right',
    ]);
  });

  /**
   * A table whose every column is pinned has no last unheld column, and
   * needs none: nothing scrolls out from under a frame.
   */
  it('holds nothing on the right when every column is pinned', () => {
    const view = projectRecord(
      definition(),
      config({
        table: {
          columns: [{ field: 'id' }, { field: 'amount', pinned: true }],
        },
      }),
      { total: 0, exact: true, list: [] },
    );

    expect(view.columns.map(column => column.pinned)).toEqual(['left', 'left']);
  });

  it('uses the renderer key a field declares', () => {
    const view = projectRecord(
      definition(),
      config({ table: { columns: [{ field: 'warehouse', width: 120 }] } }),
      { total: 0, exact: true, list: [] },
    );
    expect(view.columns[0]).toMatchObject({ cell: 'status', width: 120 });
  });

  it('drops a column whose field has disappeared', () => {
    const view = projectRecord(
      definition(),
      config({ table: { columns: [{ field: 'gone' }, { field: 'id' }] } }),
      { total: 0, exact: true, list: [] },
    );
    expect(view.columns.map(column => column.field)).toEqual(['id']);
  });

  it('reports the cursor of a cursor page', () => {
    const view = projectRecord(definition(), config(), {
      list: rows,
      nextCursor: 'c2',
    });
    expect(view.paging).toEqual({
      mode: 'cursor',
      nextCursor: 'c2',
      hasNext: true,
    });
  });

  it('reads a nested row key', () => {
    const def = definition({
      record: { rowKey: 'meta.id', paging: 'paged', layouts: ['table'] },
    });
    const view = projectRecord(def, config(), {
      total: 1,
      exact: true,
      list: [{ meta: { id: 'N1' } }],
    });
    expect(view.rows[0].key).toBe('N1');
  });

  it('refuses a definition without the record capability', () => {
    expect(() =>
      projectRecord(definition({ record: undefined }), config(), {
        total: 0,
        exact: true,
        list: [],
      }),
    ).toThrow(/no record capability/);
  });
});
