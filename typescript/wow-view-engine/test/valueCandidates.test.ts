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
  AggregationGroupType,
  type AggregationQuery,
  FilterOperator,
  AggregationMetricType,
  type DescriptorResult,
  SortDirection,
  StringComparison,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  compileAnalysis,
  DEFAULT_RUNTIME_LIMITS,
  MemoryViewStore,
  validateAnalysis,
  ViewEngine,
  type DataViewDefinition,
  type FieldDefinition,
  type RecordData,
  type SourceOptions,
  type ViewSource,
} from '../src/index.js';
import {
  narrowValueCandidates,
  readValueCandidates,
  valueCandidateField,
  valueCandidateNarrowing,
  valueCandidatesConfig,
} from '../src/analysis/candidates.js';
import {
  deferred,
  nextTask,
  NOW,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testSource,
  resourcesOf,
} from './fixtures.js';
import { ordersDescriptor, read } from './fixtures/descriptor.js';

const kinds = builtinFieldKindRegistry;
const CONTEXT = { now: NOW, timeZone: 'UTC' };

function fieldOf(definition: DataViewDefinition, name: string) {
  const field = definition.fields.find(entry => entry.name === name);
  if (!field) throw new Error(`No field ${name}`);
  return field;
}

/** Orders with a few more fields, each missing one reason to be offered. */
function catalogue(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'channel',
        label: 'Channel',
        kind: 'enum',
        options: [{ value: 'web', label: 'Web' }],
      },
      { name: 'customer', label: 'Customer', kind: 'reference', remote: 'c' },
    ],
    analysis: {
      ...base.analysis!,
      fields: [
        ...base.analysis!.fields,
        ...['channel', 'customer', 'amount'].map(field => ({
          field,
          groups: [AggregationGroupType.TERMS],
          functions: [],
        })),
      ],
    },
  };
}

describe('value candidates in the analysis kernel', () => {
  it('offers the values of a text field the data can group by value, and of no other', () => {
    const definition = catalogue();
    const offered = (name: string) =>
      valueCandidateField(definition, name, kinds)?.name ?? null;

    expect(offered('warehouse')).toBe('warehouse');
    // Declared text, but never grouped by value.
    expect(offered('status')).toBeNull();
    // A closed set lists itself; a remote one is the host's to search.
    expect(offered('channel')).toBeNull();
    expect(offered('customer')).toBeNull();
    // A number is compared as one, not picked as a word.
    expect(offered('amount')).toBeNull();
    expect(offered('nowhere')).toBeNull();
    // Records the definition does not let be counted list nothing.
    expect(
      valueCandidateField(
        { ...definition, analysis: { ...definition.analysis!, count: false } },
        'warehouse',
        kinds,
      ),
    ).toBeNull();
    expect(
      valueCandidateField(
        { ...definition, analysis: undefined },
        'warehouse',
        kinds,
      ),
    ).toBeNull();
  });

  it('compiles the candidates as a count by value, most frequent first, one row past the limit', () => {
    const definition = ordersDefinition();
    const config = valueCandidatesConfig(
      definition,
      fieldOf(definition, 'warehouse'),
      kinds,
    );
    expect(validateAnalysis(definition, config, kinds)).toEqual([]);

    const query = compileAnalysis(definition, config, {
      kinds,
      context: CONTEXT,
    });
    expect(query).toEqual({
      filter: { op: FilterOperator.MATCH_ALL },
      groupBy: [
        {
          type: AggregationGroupType.TERMS,
          field: 'warehouse',
          alias: 'value',
        },
      ],
      metrics: [{ type: AggregationMetricType.COUNT, alias: 'count' }],
      sort: [
        { field: 'count', direction: SortDirection.DESC },
        { field: 'value', direction: SortDirection.ASC },
      ],
      // Fifty asked for, and the probe row that says whether there are more.
      limit: 51,
    });
  });

  it("stays under the definition's own ceiling", () => {
    const base = ordersDefinition();
    const definition = {
      ...base,
      analysis: { ...base.analysis!, limits: { maxLimit: 20 } },
    };
    const config = valueCandidatesConfig(
      definition,
      fieldOf(definition, 'warehouse'),
      kinds,
    );
    expect(config.limit).toBe(20);
    // On the ceiling there is no row left to probe with.
    expect(
      compileAnalysis(definition, config, { kinds, context: CONTEXT }).limit,
    ).toBe(20);
    expect(
      valueCandidatesConfig(
        definition,
        fieldOf(definition, 'warehouse'),
        kinds,
        '',
        { ...DEFAULT_RUNTIME_LIMITS, maxAnalysisRows: 5 },
      ).limit,
    ).toBe(5);
  });

  it('narrows at the source by substring, else by prefix, else not at all', () => {
    const definition = ordersDefinition();
    const warehouse = fieldOf(definition, 'warehouse');
    const narrowed = (field: FieldDefinition, query: string) =>
      compileAnalysis(
        definition,
        valueCandidatesConfig(definition, field, kinds, query),
        { kinds, context: CONTEXT },
      ).filter;

    expect(narrowed(warehouse, '  ber ')).toEqual({
      op: FilterOperator.CONTAINS,
      field: 'warehouse',
      value: 'ber',
      stringComparison: StringComparison.CASE_INSENSITIVE,
    });
    expect(narrowed(warehouse, '   ')).toEqual({
      op: FilterOperator.MATCH_ALL,
    });

    const prefixOnly: FieldDefinition = {
      ...warehouse,
      operators: [FilterOperator.EQ, FilterOperator.STARTS_WITH],
    };
    expect(valueCandidateNarrowing(prefixOnly, kinds)).toBe(
      FilterOperator.STARTS_WITH,
    );
    expect(narrowed(prefixOnly, 'ber')).toMatchObject({
      op: FilterOperator.STARTS_WITH,
    });

    const exactOnly: FieldDefinition = {
      ...warehouse,
      operators: [FilterOperator.EQ, FilterOperator.IN],
    };
    expect(valueCandidateNarrowing(exactOnly, kinds)).toBeNull();
    expect(narrowed(exactOnly, 'ber')).toEqual({
      op: FilterOperator.MATCH_ALL,
    });
  });

  it('reads the probe row as more values, and leaves out what cannot be compared with', () => {
    const definition = ordersDefinition();
    const config = {
      ...valueCandidatesConfig(
        definition,
        fieldOf(definition, 'warehouse'),
        kinds,
      ),
      limit: 3,
    };
    const rows: RecordData[] = [
      { value: 'CN', count: 5 },
      { value: '', count: 4 },
      { value: 7, count: 3 },
      { value: 'JP', count: 2 },
    ];
    expect(readValueCandidates(definition, config, rows)).toEqual({
      values: [{ value: 'CN', count: 5 }],
      complete: false,
    });
    expect(readValueCandidates(definition, config, rows.slice(0, 3))).toEqual({
      values: [{ value: 'CN', count: 5 }],
      complete: true,
    });
    // A count that did not come back as a number is no count at all.
    expect(
      readValueCandidates(definition, config, [{ value: 'CN' }]).values,
    ).toEqual([{ value: 'CN', count: 0 }]);
  });

  it('narrows candidates in hand the way the source would', () => {
    const definition = ordersDefinition();
    const warehouse = fieldOf(definition, 'warehouse');
    const values = [
      { value: 'Berlin', count: 3 },
      { value: 'Alberta', count: 2 },
    ];
    expect(
      narrowValueCandidates(values, warehouse, kinds, 'BER').map(v => v.value),
    ).toEqual(['Berlin', 'Alberta']);
    expect(
      narrowValueCandidates(
        values,
        {
          ...warehouse,
          operators: [FilterOperator.EQ, FilterOperator.STARTS_WITH],
        },
        kinds,
        'ber',
      ).map(v => v.value),
    ).toEqual(['Berlin']);
    expect(
      narrowValueCandidates(
        values,
        { ...warehouse, stringComparison: StringComparison.CASE_SENSITIVE },
        kinds,
        'BER',
      ),
    ).toEqual([]);
    expect(narrowValueCandidates(values, warehouse, kinds, ' ')).toEqual(
      values,
    );
  });
});

function answering(rows: (query: AggregationQuery) => RecordData[]) {
  const aggregate = vi.fn((query: AggregationQuery, options?: SourceOptions) =>
    Promise.resolve(rows(query)).then(answer => {
      options?.signal?.throwIfAborted();
      return { rows: answer };
    }),
  );
  return { source: testSource({ aggregate }) as ViewSource, aggregate };
}

function openOn(source: ViewSource, definition = ordersDefinition()) {
  const engine = new ViewEngine({
    resources: resourcesOf([definition], () => source),
    store: new MemoryViewStore({ instances: [] }),
    environment: testEnvironment().environment,
  });
  return engine.create('orders', {
    title: 'Scratch',
    audience: 'personal',
    config: recordConfig(),
  });
}

describe('a view runtime offers value candidates', () => {
  it('asks once per question within the injected scope, and keeps the answer for the life of the view', async () => {
    const { source, aggregate } = answering(() => [
      { value: 'CN', count: 2 },
      { value: 'JP', count: 1 },
    ]);
    const runtime = openOn(source);
    const warehouse = runtime.valueCandidates('warehouse');
    // One source per field, so an editor may key an effect on it.
    expect(runtime.valueCandidates('warehouse')).toBe(warehouse);
    expect(runtime.valueCandidates('status')).toBeNull();

    await expect(warehouse!.search('')).resolves.toEqual({
      values: [
        { value: 'CN', count: 2 },
        { value: 'JP', count: 1 },
      ],
      complete: true,
    });
    await warehouse!.search('  ');
    // The whole list is known: narrowing it asks nothing more.
    await expect(warehouse!.search('j')).resolves.toEqual({
      values: [{ value: 'JP', count: 1 }],
      complete: true,
    });
    expect(aggregate).toHaveBeenCalledTimes(1);

    // Another scope is another set of records: asked again, under it.
    runtime.setScopeFilter({
      op: 'and',
      children: [
        { field: 'status', operator: FilterOperator.EQ, value: 'PENDING' },
      ],
    });
    const before = aggregate.mock.calls.length;
    await warehouse!.search('');
    expect(aggregate.mock.calls.length).toBe(before + 1);
    expect(
      aggregate.mock.calls[aggregate.mock.calls.length - 1][0].filter,
    ).toEqual({
      op: FilterOperator.EQ,
      field: 'status',
      value: 'PENDING',
    });
    runtime.dispose();
  });

  /**
   * The values offered are the data's, and a refresh is the data read
   * again: kept past it, the list would offer values the rows no longer
   * hold, with counts they no longer have.
   */
  it('asks again after the view is refreshed', async () => {
    const { source, aggregate } = answering(() => [{ value: 'CN', count: 2 }]);
    const runtime = openOn(source);
    const warehouse = runtime.valueCandidates('warehouse')!;

    await warehouse.search('');
    await warehouse.search('');
    expect(aggregate).toHaveBeenCalledTimes(1);

    runtime.refresh();
    await warehouse.search('');
    expect(aggregate).toHaveBeenCalledTimes(2);
    runtime.dispose();
  });

  it('asks the source to narrow a list it could not answer whole', async () => {
    const { source, aggregate } = answering(query =>
      query.filter?.op === FilterOperator.CONTAINS
        ? [{ value: 'Berlin', count: 1 }]
        : Array.from({ length: 51 }, (_, at) => ({
            value: `W${at}`,
            count: 100 - at,
          })),
    );
    const runtime = openOn(source);
    const warehouse = runtime.valueCandidates('warehouse')!;

    const top = await warehouse.search('');
    expect(top.values).toHaveLength(50);
    expect(top.complete).toBe(false);

    await expect(warehouse.search('ber')).resolves.toEqual({
      values: [{ value: 'Berlin', count: 1 }],
      complete: true,
    });
    await warehouse.search('ber');
    expect(aggregate).toHaveBeenCalledTimes(2);
    runtime.dispose();
  });

  it('narrows in hand a field the source cannot narrow', async () => {
    const base = ordersDefinition();
    const definition = {
      ...base,
      fields: base.fields.map(field =>
        field.name === 'warehouse'
          ? {
              ...field,
              operators: [FilterOperator.EQ, FilterOperator.IN],
            }
          : field,
      ),
    };
    const { source, aggregate } = answering(() =>
      Array.from({ length: 51 }, (_, at) => ({ value: `W${at}`, count: 1 })),
    );
    const runtime = openOn(source, definition);
    const found = await runtime.valueCandidates('warehouse')!.search('w49');
    expect(found).toEqual({
      values: [{ value: 'W49', count: 1 }],
      complete: false,
    });
    expect(aggregate).toHaveBeenCalledTimes(1);
    expect(aggregate.mock.calls[0][0].filter).toEqual({
      op: FilterOperator.MATCH_ALL,
    });
    runtime.dispose();
  });

  it("stops with the caller's signal and keeps nothing it did not finish", async () => {
    const { source, aggregate } = answering(() => [{ value: 'CN', count: 1 }]);
    const runtime = openOn(source);
    const warehouse = runtime.valueCandidates('warehouse')!;
    const controller = new AbortController();
    const asked = warehouse.search('', { signal: controller.signal });
    controller.abort();
    await expect(asked).rejects.toThrow();
    await warehouse.search('');
    expect(aggregate).toHaveBeenCalledTimes(2);
    runtime.dispose();
  });

  it('refuses a question the definition cannot take, and passes on what the source threw', async () => {
    const failing = testSource({
      aggregate: vi.fn(() => Promise.reject(new Error('down'))),
    });
    const runtime = openOn(failing);
    await expect(
      runtime.valueCandidates('warehouse')!.search(''),
    ).rejects.toThrow('down');
    runtime.dispose();

    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store: new MemoryViewStore({ instances: [] }),
      limits: { ...DEFAULT_RUNTIME_LIMITS, maxAnalysisRows: 0 },
    });
    const starved = engine.create('orders', {
      title: 'Scratch',
      audience: 'personal',
      config: recordConfig(),
    });
    await expect(
      starved.valueCandidates('warehouse')!.search(''),
    ).rejects.toThrow('The values of warehouse cannot be asked for');
    starved.dispose();
  });

  it('bounds cached search answers with LRU eviction (#9904)', async () => {
    const { source, aggregate } = answering(() =>
      Array.from({ length: 51 }, (_, at) => ({ value: `W${at}`, count: 1 })),
    );
    const runtime = openOn(source);
    const warehouse = runtime.valueCandidates('warehouse')!;

    for (let i = 0; i < 128; i += 1) await warehouse.search(`q${i}`);
    expect(aggregate).toHaveBeenCalledTimes(128);

    // Touch q0 so it stays hot; q1 is now the oldest entry.
    await warehouse.search('q0');
    expect(aggregate).toHaveBeenCalledTimes(128);

    // Push one more distinct search past the 128-entry cap: evicts q1.
    await warehouse.search('q128');
    expect(aggregate).toHaveBeenCalledTimes(129);

    // q0 is still cached, q1 must be fetched again.
    await warehouse.search('q0');
    expect(aggregate).toHaveBeenCalledTimes(129);
    await warehouse.search('q1');
    expect(aggregate).toHaveBeenCalledTimes(130);
    runtime.dispose();
  });

  it('never marks candidates complete or narrows from a cached unnarrowed list when hidesGroups is true', async () => {
    const base = ordersDefinition();
    const hidingDef: DataViewDefinition = {
      ...base,
      analysis: { ...base.analysis!, hidesGroups: true },
    };
    const cfg = valueCandidatesConfig(
      hidingDef,
      fieldOf(hidingDef, 'warehouse'),
      kinds,
    );
    const read = readValueCandidates(hidingDef, cfg, [
      { value: 'CN', count: 10 },
    ]);
    expect(read).toEqual({
      values: [{ value: 'CN', count: 10 }],
      complete: false,
      hidesGroups: true,
    });

    const { source, aggregate } = answering(() => [{ value: 'CN', count: 10 }]);
    const engine = new ViewEngine({
      resources: resourcesOf([hidingDef], () => source),
      store: new MemoryViewStore({ instances: [] }),
    });
    const runtime = engine.create('orders', {
      title: 'Scratch',
      audience: 'personal',
      config: recordConfig(),
    });
    const warehouse = runtime.valueCandidates('warehouse')!;
    const initial = await warehouse.search('');
    expect(initial.complete).toBe(false);
    expect(initial.hidesGroups).toBe(true);
    // Because the unnarrowed list may omit hidden groups, a narrowed query must
    // still ask the source instead of short-circuiting to client-side filtering.
    const narrowed = await warehouse.search('US');
    expect(narrowed.complete).toBe(false);
    expect(narrowed.hidesGroups).toBe(true);
    expect(aggregate).toHaveBeenCalledTimes(2);
    runtime.dispose();
  });

  it.each([false, true])(
    'reads an answer by the descriptor that came while it was on its way: hidesGroups %s',
    async hidesGroups => {
      const rows = deferred<{ rows: RecordData[] }>();
      const described = deferred<DescriptorResult>();
      const source = testSource({
        aggregate: () => rows.promise,
        describe: () => described.promise,
      });
      const engine = new ViewEngine({
        resources: resourcesOf([ordersDefinition()], () => source),
        store: new MemoryViewStore({ instances: [] }),
      });
      const runtime = engine.create('orders', {
        title: 'Scratch',
        audience: 'personal',
        config: recordConfig(),
      });
      const searching = runtime.valueCandidates('warehouse')!.search('');

      const { analysis } = ordersDescriptor();
      described.resolve(
        read(ordersDescriptor({ analysis: { ...analysis, hidesGroups } })),
      );
      await nextTask();
      rows.resolve({ rows: [{ value: 'CN', count: 9 }] });

      await expect(searching).resolves.toEqual({
        values: [{ value: 'CN', count: 9 }],
        complete: !hidesGroups,
        ...(hidesGroups ? { hidesGroups } : {}),
      });
      runtime.dispose();
    },
  );

  it('keeps hidesGroups on an in-flight answer asked while groups were hidden even if a non-hiding descriptor arrives first', async () => {
    const rows = deferred<{ rows: RecordData[] }>();
    const { analysis } = ordersDescriptor();
    const described = vi
      .fn<() => Promise<DescriptorResult>>()
      .mockResolvedValueOnce(
        read(
          ordersDescriptor({
            version: 'v1',
            analysis: { ...analysis, hidesGroups: true },
          }),
        ),
      )
      .mockResolvedValueOnce(
        read(
          ordersDescriptor({
            version: 'v2',
            analysis: { ...analysis, hidesGroups: false },
          }),
        ),
      );
    const source = testSource({
      aggregate: () => rows.promise,
      describe: described,
    });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => source),
      store: new MemoryViewStore({ instances: [] }),
    });
    const runtime = engine.create('orders', {
      title: 'Scratch',
      audience: 'personal',
      config: recordConfig(),
    });
    await nextTask();
    const searching = runtime.valueCandidates('warehouse')!.search('');

    // Revalidate descriptor to hidesGroups: false while the query is in flight.
    const { capabilities } = engine as unknown as {
      capabilities: {
        recheck(sourceKey: string, code: string): Promise<boolean>;
      };
    };
    await capabilities.recheck('orders', 'refused');
    rows.resolve({ rows: [{ value: 'CN', count: 9 }] });

    // The rows were counted while small groups were hidden, so this answer
    // must still carry hidesGroups: true and complete: false (and not be cached).
    await expect(searching).resolves.toEqual({
      values: [{ value: 'CN', count: 9 }],
      complete: false,
      hidesGroups: true,
    });
    runtime.dispose();
  });

  /**
   * What a Wow server says where small groups are hidden: no record may be
   * read either (`DatasetMinimumGroupTest`). The orders declare a record
   * view, so the definition is refused as a whole, and what it says of
   * hidden groups holds all the same.
   */
  describe('over a descriptor that hides small groups and takes the records away', () => {
    const HIDDEN = {
      values: [{ value: 'CN', count: 9 }],
      complete: false,
      hidesGroups: true,
    };

    function described(version: string, hidesGroups: boolean) {
      const base = ordersDescriptor();
      return read(
        ordersDescriptor({
          version,
          record: { ...base.record, paging: [] },
          analysis: { ...base.analysis, hidesGroups },
        }),
      );
    }

    /** A view made before its source described itself. */
    function undescribed() {
      const late = deferred<DescriptorResult>();
      const describe = vi.fn(() => late.promise);
      const aggregate = vi
        .fn<(query: AggregationQuery) => Promise<{ rows: RecordData[] }>>()
        .mockResolvedValue({ rows: [{ value: 'CN', count: 9 }] });
      const source = testSource({ aggregate, describe });
      const engine = new ViewEngine({
        resources: resourcesOf([ordersDefinition()], () => source),
        store: new MemoryViewStore({ instances: [] }),
        onIssue: vi.fn(),
      });
      const runtime = engine.create('orders', {
        title: 'Scratch',
        audience: 'personal',
        config: recordConfig(),
      });
      return {
        runtime,
        aggregate,
        /** The first descriptor lands. */
        async lands(descriptor: DescriptorResult) {
          late.resolve(descriptor);
          await nextTask();
          expect(
            runtime.getSnapshot().issues.map(({ code }) => code),
          ).toContain('view.definition.invalid');
        },
        /** A later one, read as the source is checked again. */
        async redescribed(descriptor: DescriptorResult) {
          describe.mockResolvedValue(descriptor);
          const { capabilities } = engine as unknown as {
            capabilities: {
              recheck(sourceKey: string, code: string): Promise<boolean>;
            };
          };
          await expect(capabilities.recheck('orders', 'refused')).resolves.toBe(
            true,
          );
        },
      };
    }

    it('marks what is asked from then on, and answers nothing from what was whole before', async () => {
      const { runtime, aggregate, lands, redescribed } = undescribed();
      const warehouse = runtime.valueCandidates('warehouse')!;
      await expect(warehouse.search('')).resolves.toMatchObject({
        complete: true,
      });
      await warehouse.search('U');
      expect(aggregate).toHaveBeenCalledTimes(1);

      await lands(described('v1', true));

      expect(runtime.definition.analysis?.hidesGroups).toBe(true);
      const now = runtime.valueCandidates('warehouse')!;
      await expect(now.search('')).resolves.toEqual(HIDDEN);
      await expect(now.search('U')).resolves.toEqual(HIDDEN);
      expect(aggregate).toHaveBeenCalledTimes(3);
      expect(aggregate.mock.calls[2][0].filter).toMatchObject({
        op: FilterOperator.CONTAINS,
        value: 'U',
      });

      // Refused still, but every group is told of again: so is the list.
      await redescribed(described('v2', false));
      expect(runtime.definition.analysis?.hidesGroups).not.toBe(true);
      await expect(now.search('')).resolves.toEqual({
        values: HIDDEN.values,
        complete: true,
      });
      expect(aggregate).toHaveBeenCalledTimes(4);
      runtime.dispose();
    });

    it('marks an answer that was on its way, and does not keep it', async () => {
      const { runtime, aggregate, lands } = undescribed();
      const rows = deferred<{ rows: RecordData[] }>();
      aggregate.mockReturnValueOnce(rows.promise);
      const warehouse = runtime.valueCandidates('warehouse')!;
      const searching = warehouse.search('');

      await lands(described('v1', true));
      rows.resolve({ rows: [{ value: 'CN', count: 9 }] });

      await expect(searching).resolves.toEqual(HIDDEN);
      expect(aggregate).toHaveBeenCalledTimes(1);
      await expect(warehouse.search('U')).resolves.toEqual(HIDDEN);
      expect(aggregate).toHaveBeenCalledTimes(2);
      await expect(warehouse.search('')).resolves.toEqual(HIDDEN);
      expect(aggregate).toHaveBeenCalledTimes(3);
      runtime.dispose();
    });
  });
});
