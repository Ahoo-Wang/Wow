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
 * That a source hides the groups of few records is in its descriptor, and
 * the descriptor may land after the query did: a view made on a cold cache,
 * one opened past the deadline, a policy that starts while the view is open.
 * The answer on screen then read a hidden month as 0, and kept saying so
 * (#10806). It is dropped, and asked again under the new word. What a board's
 * filter offers follows the same word: it serves no list its source refuses
 * since, and drops no mark before the source says so.
 */

import {
  AggregationDateUnit,
  AggregationGroupType,
  type DescriptorResult,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import {
  DESCRIBE_DEADLINE_MS,
  DESCRIPTOR_MAX_AGE_MS,
} from '../src/capabilities/index.js';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type CartesianData,
  type RecordData,
  type ViewInstance,
  type ViewRuntime,
} from '../src/index.js';
import { DashboardViewRuntime } from '../src/runtime/dashboardRuntime.js';
import { misreadGroups, syncHidesGroups } from '../src/runtime/scopeHold.js';
import {
  analysisConfig,
  dashboardConfig,
  deferred,
  namedOrdersDefinition,
  nextTask,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  savedInstance,
  testEnvironment,
  testSource,
} from './fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from './fixtures/descriptor.js';

const month = (n: number) => Date.UTC(2026, n - 1, 1);

/** Orders by month: July's group did not come back, hidden or empty. */
const MONTHS: RecordData[] = [
  { month: month(6), orders: 9 },
  { month: month(8), orders: 7 },
];

const BY_MONTH: AnalysisViewConfig = analysisConfig({
  groups: [
    {
      type: AggregationGroupType.DATE_HISTOGRAM,
      field: 'createdAt',
      alias: 'month',
      unit: AggregationDateUnit.MONTH,
      timeZone: 'UTC',
    },
  ],
  layout: 'chart',
  chart: {
    type: 'line',
    cartesian: { x: 'month', series: [{ metric: 'orders' }] },
  },
});

const SAVED: ViewInstance = {
  id: 'by-month',
  definitionId: 'orders',
  title: 'Orders by month',
  scope: 'personal',
  revision: '1',
  config: BY_MONTH,
};

/** The source's descriptor; one said again is a new version of it. */
function described(
  hidesGroups: boolean,
  version = 1,
  /** Whether the creation time may still be grouped by. */
  grouped = true,
  /** Whether records may be read, which a server that hides groups denies. */
  records = true,
): DescriptorResult {
  const base = ordersDescriptor();
  const whole = describedField('createdAt').aggregate!;
  return read({
    ...base,
    version: `sha256:orders-${version}`,
    record: records ? base.record : { ...base.record, paging: [] },
    fields: namedOrdersDefinition().fields.map(({ name }) =>
      name === 'createdAt' && !grouped
        ? describedField(name, { aggregate: { ...whole, groups: [] } })
        : describedField(name),
    ),
    analysis: { ...base.analysis, ...(hidesGroups ? { hidesGroups } : {}) },
  });
}

function harness(describe: () => Promise<DescriptorResult>) {
  const describing = vi.fn(describe);
  const aggregate = vi.fn(() =>
    Promise.resolve({ rows: MONTHS.map(row => ({ ...row })) }),
  );
  const source = testSource({ aggregate, describe: describing });
  const clock = testEnvironment();
  const engine = new ViewEngine({
    resources: resourcesOf([namedOrdersDefinition()], () => source),
    store: new MemoryViewStore({ instances: [SAVED] }),
    environment: clock.environment,
    onIssue: vi.fn(),
  });
  return {
    engine,
    source,
    aggregate,
    clock,
    /** The page comes back when the descriptor is due, and finds `next`. */
    async redescribed(next: DescriptorResult) {
      describing.mockResolvedValue(next);
      clock.advance(DESCRIPTOR_MAX_AGE_MS);
      clock.setVisible(false);
      clock.setVisible(true);
      await nextTask();
    },
  };
}

type Analysis = ViewRuntime<AnalysisViewConfig>;

/** The orders the chart on screen says July had; none without a chart. */
function july(runtime: Analysis): number | null | undefined {
  const data = runtime.getSnapshot().result?.data;
  if (data?.kind !== 'analysis') return undefined;
  const { points } = data.view.chart as CartesianData;
  return points.find(point => point.x === month(7))?.values.orders;
}

const created = (engine: ViewEngine): Analysis =>
  engine.create('orders', {
    title: 'New',
    audience: 'personal',
    config: BY_MONTH,
  });

describe('a descriptor that says of hidden groups after the query was asked', () => {
  it('corrects a view made on a cold cache', async () => {
    const late = deferred<DescriptorResult>();
    const { engine, aggregate } = harness(() => late.promise);
    const runtime = created(engine);
    await nextTask();
    // Nothing said yet that a month may be hidden.
    expect(july(runtime)).toBe(0);

    late.resolve(described(true));
    await nextTask();
    expect(july(runtime)).toBeNull();
    expect(aggregate).toHaveBeenCalledTimes(2);
  });

  it('corrects a view opened past the deadline', async () => {
    const late = deferred<DescriptorResult>();
    const { engine, clock } = harness(() => late.promise);
    const opening = engine.open(SAVED.id);
    await nextTask();
    clock.advance(DESCRIBE_DEADLINE_MS);
    const runtime = (await opening) as Analysis;
    await nextTask();
    expect(july(runtime)).toBe(0);

    late.resolve(described(true));
    await nextTask();
    expect(july(runtime)).toBeNull();
  });

  it('corrects a view opened when the first descriptor could not be read', async () => {
    const { engine, redescribed } = harness(() =>
      Promise.reject(new Error('503')),
    );
    const runtime = (await engine.open(SAVED.id)) as Analysis;
    await nextTask();
    expect(july(runtime)).toBe(0);

    await redescribed(described(true));
    expect(july(runtime)).toBeNull();
  });

  it('never lands the answer that was on its way', async () => {
    const late = deferred<DescriptorResult>();
    const slow = deferred<{ rows: RecordData[] }>();
    const { engine, aggregate } = harness(() => late.promise);
    aggregate.mockReturnValueOnce(slow.promise);
    const runtime = created(engine);
    await nextTask();
    expect(runtime.getSnapshot().query.status).toBe('loading');

    late.resolve(described(true));
    await nextTask();
    expect(aggregate).toHaveBeenCalledTimes(2);
    expect(july(runtime)).toBeNull();

    slow.resolve({ rows: MONTHS });
    await nextTask();
    expect(july(runtime)).toBeNull();
    expect(runtime.getSnapshot().query.status).toBe('success');
  });
});

describe('a policy that changes while the view is open', () => {
  it.each([
    ['starts', false, 0, null],
    ['ends', true, null, 0],
  ])(
    'is what the months read by once it %s',
    async (_, hidden, before, after) => {
      const { engine, redescribed } = harness(() =>
        Promise.resolve(described(hidden)),
      );
      const runtime = (await engine.open(SAVED.id)) as Analysis;
      await nextTask();
      expect(july(runtime)).toBe(before);

      await redescribed(described(!hidden, 2));
      expect(july(runtime)).toBe(after);
    },
  );

  it('leaves no 0 on screen where the view cannot be asked again', async () => {
    const { engine, aggregate, redescribed } = harness(() =>
      Promise.resolve(described(false)),
    );
    const runtime = (await engine.open(SAVED.id)) as Analysis;
    await nextTask();
    aggregate.mockRejectedValue(new Error('offline'));

    await redescribed(described(true, 2));
    expect(runtime.getSnapshot().query.status).toBe('error');
    expect(runtime.getSnapshot().result).toBeNull();
  });

  it('sends nothing for a view the new version refuses, and drops its answer', async () => {
    const { engine, aggregate, redescribed } = harness(() =>
      Promise.resolve(described(false)),
    );
    const runtime = (await engine.open(SAVED.id)) as Analysis;
    await nextTask();

    await redescribed(described(true, 2, false));
    const { issues, query, result } = runtime.getSnapshot();
    expect(issues.some(found => found.severity === 'error')).toBe(true);
    expect(query.status).toBe('idle');
    expect(result).toBeNull();
    expect(aggregate).toHaveBeenCalledTimes(1);

    // Admitted again, it runs as a view never run does.
    await redescribed(described(true, 3));
    expect(july(runtime)).toBeNull();
    expect(aggregate).toHaveBeenCalledTimes(2);
  });

  it('drops the answer where the new version refuses the whole definition too', async () => {
    const { engine, aggregate, redescribed } = harness(() =>
      Promise.resolve(described(false)),
    );
    const runtime = (await engine.open(SAVED.id)) as Analysis;
    await nextTask();
    expect(july(runtime)).toBe(0);

    // The orders declare a record view, and no record may be read.
    await redescribed(described(true, 2, true, false));
    const { issues, query, result } = runtime.getSnapshot();
    expect(issues.map(({ code }) => code)).toContain('view.definition.invalid');
    expect(query.status).toBe('idle');
    expect(result).toBeNull();
    expect(aggregate).toHaveBeenCalledTimes(1);

    await redescribed(described(true, 3));
    expect(july(runtime)).toBeNull();
    expect(aggregate).toHaveBeenCalledTimes(2);
  });

  it('asks nothing again where the word stands, nor for a view of records', async () => {
    const { engine, source, aggregate, redescribed } = harness(() =>
      Promise.resolve(described(true)),
    );
    const runtime = (await engine.open(SAVED.id)) as Analysis;
    const records = await engine.open('system:orders:all');
    await nextTask();
    const { result } = runtime.getSnapshot();

    await redescribed(described(true, 2));
    expect(runtime.getSnapshot().result).toBe(result);
    expect(aggregate).toHaveBeenCalledTimes(1);

    await redescribed(described(false, 3));
    expect(records.getSnapshot().result).not.toBeNull();
    expect(source.paged).toHaveBeenCalledTimes(1);
  });
});

describe('what a board filter offers over a source that says of hidden groups', () => {
  const VALUES = [
    { value: 'CN', count: 3 },
    { value: 'EU', count: 1 },
  ];
  /** The answer that lists `values`, as a source that hides groups says it. */
  const listed = (hidesGroups: boolean, values = VALUES) =>
    hidesGroups
      ? { values, complete: false, hidesGroups: true }
      : { values, complete: true };

  /** The orders' source, whose descriptor `said` answers. */
  const ordersSource = (said: () => Promise<DescriptorResult>) => {
    const aggregate = vi.fn(() =>
      Promise.resolve({ rows: VALUES.map(row => ({ ...row })) }),
    );
    return testSource({ aggregate, describe: said });
  };

  /** What the orders say; `records` is whether records may be read. */
  function says(version: number, hidesGroups: boolean, records = true) {
    const base = ordersDescriptor();
    return read({
      ...base,
      version: `sha256:orders-${version}`,
      record: records ? base.record : { ...base.record, paging: [] },
      analysis: { ...base.analysis, ...(hidesGroups ? { hidesGroups } : {}) },
    });
  }

  /** A board whose `region` filter is wired to the orders' warehouse. */
  async function board(hidesGroups: boolean) {
    const describing = vi.fn(() => Promise.resolve(says(1, hidesGroups)));
    const source = ordersSource(describing);
    const clock = testEnvironment();
    const engine = new ViewEngine({
      resources: resourcesOf(
        [ordersDefinition(), overviewDefinition()],
        () => source,
      ),
      store: new MemoryViewStore({
        instances: [
          savedInstance({ id: 'list' }),
          savedInstance({
            id: 'board',
            definitionId: 'overview',
            config: dashboardConfig({
              fields: [{ name: 'region', label: 'Region', kind: 'string' }],
              panels: [
                {
                  id: 'a',
                  kind: 'view',
                  instanceId: 'list',
                  bindings: [
                    { dashboardField: 'region', panelField: 'warehouse' },
                  ],
                  layout: { x: 0, y: 0, w: 8, h: 4 },
                },
              ],
            }),
          }),
        ],
      }),
      environment: clock.environment,
      onIssue: vi.fn(),
    });
    const runtime = await engine.open('board');
    await nextTask();
    if (!(runtime instanceof DashboardViewRuntime))
      throw new Error('expected a dashboard');
    return {
      engine,
      runtime,
      source,
      /** The page comes back when the descriptor is due, and finds `next`. */
      async redescribed(next: DescriptorResult) {
        describing.mockResolvedValue(next);
        clock.advance(DESCRIPTOR_MAX_AGE_MS);
        clock.setVisible(false);
        clock.setVisible(true);
        await nextTask();
      },
    };
  }

  it.each([
    ['hides no groups, before or after', false],
    ['hides small groups, before and after', true],
  ])(
    'serves nothing from before a descriptor that refuses the definition whole and %s',
    async (_, hidesGroups) => {
      const { runtime, source, redescribed } = await board(hidesGroups);
      const before = runtime.valueCandidates('region')!;
      await expect(before.search('')).resolves.toEqual(listed(hidesGroups));
      await before.search('U');
      const asked = vi.mocked(source.aggregate).mock.calls.length;

      // The orders declare a record view, and no record may be read. The word
      // on hidden groups stands, so the refusal is all there is to tell.
      await redescribed(says(2, hidesGroups, false));

      const nothing = { ...listed(hidesGroups, []), complete: false };
      expect(runtime.valueCandidates('region')).toBeNull();
      // An editor that still holds the source of before hears of no value.
      await expect(before.search('U')).resolves.toEqual(nothing);
      await expect(before.search('')).resolves.toEqual(nothing);
      expect(source.aggregate).toHaveBeenCalledTimes(asked);

      // Admitted again, the values are counted again.
      await redescribed(says(3, hidesGroups));
      await expect(
        runtime.valueCandidates('region')!.search(''),
      ).resolves.toEqual(listed(hidesGroups));
      expect(source.aggregate).toHaveBeenCalledTimes(asked + 1);
    },
  );

  it('keeps the mark over a source registered in its place until that one describes itself', async () => {
    const { engine, runtime, source } = await board(true);
    await expect(
      runtime.valueCandidates('region')!.search(''),
    ).resolves.toEqual(listed(true));
    expect(source.aggregate).toHaveBeenCalledTimes(1);

    const next = ordersSource(() => Promise.resolve(says(2, false)));
    engine.register({ definition: ordersDefinition(), source: next });

    // The new source is the one asked, and has said nothing of itself yet.
    await expect(
      runtime.valueCandidates('region')!.search(''),
    ).resolves.toEqual(listed(true));
    expect(next.aggregate).toHaveBeenCalledTimes(1);
    expect(source.aggregate).toHaveBeenCalledTimes(1);

    // Another view over it has it described: it hides nothing.
    await engine.open('list');
    await expect(
      runtime.valueCandidates('region')!.search(''),
    ).resolves.toEqual(listed(false));
  });
});

describe('syncHidesGroups', () => {
  const base = namedOrdersDefinition();
  const over = (hidesGroups?: boolean) => ({
    ...base,
    analysis: { ...base.analysis!, hidesGroups },
  });

  it('takes the word of the definition in force, either way, and nothing else of it', () => {
    const hiding = syncHidesGroups(base, { ...over(true), title: 'Other' });
    expect(hiding).toEqual(over(true));
    expect(syncHidesGroups(hiding, over()).analysis?.hidesGroups === true).toBe(
      false,
    );
  });

  it('hands back the same definition where there is nothing to take', () => {
    for (const current of [over(), over(false)])
      expect(syncHidesGroups(current, over(false))).toBe(current);
    const hiding = over(true);
    expect(syncHidesGroups(hiding, over(true))).toBe(hiding);
    // Nobody says that the groups are told of again.
    expect(syncHidesGroups(hiding, undefined)).toBe(hiding);
    expect(syncHidesGroups(hiding, { ...base, analysis: undefined })).toBe(
      hiding,
    );
    const records = { ...base, analysis: undefined };
    expect(syncHidesGroups(records, over(true))).toBe(records);
  });
});

describe('misreadGroups', () => {
  const { analysis } = namedOrdersDefinition();
  const over = (hidesGroups?: boolean) => ({
    analysis: { ...analysis!, hidesGroups },
  });
  const answered = {
    applied: { kind: 'analysis' },
    result: {},
    query: { status: 'success' as const },
  };
  const dropped = { result: null, query: { status: 'idle' } };

  it('drops an answer, or a question on its way, once the word has moved', () => {
    expect(misreadGroups(over(), over(true), answered)).toEqual(dropped);
    expect(misreadGroups(over(true), {}, answered)).toEqual(dropped);
    expect(
      misreadGroups(over(false), over(true), {
        ...answered,
        result: null,
        query: { status: 'loading' },
      }),
    ).toEqual(dropped);
  });

  it('leaves the rest alone', () => {
    expect(misreadGroups(over(), over(false), answered)).toBeNull();
    expect(misreadGroups(over(true), over(true), answered)).toBeNull();
    const moved = [over(false), over(true)] as const;
    expect(
      misreadGroups(...moved, { ...answered, applied: { kind: 'record' } }),
    ).toBeNull();
    // Nobody asked it yet, or it failed: there is no month to correct.
    expect(
      misreadGroups(...moved, {
        ...answered,
        result: null,
        query: { status: 'idle' },
      }),
    ).toBeNull();
    expect(
      misreadGroups(...moved, {
        ...answered,
        result: null,
        query: { status: 'error' },
      }),
    ).toBeNull();
  });
});
