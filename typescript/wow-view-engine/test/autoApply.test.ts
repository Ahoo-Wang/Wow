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

import { describe, expect, it, vi } from 'vitest';
import {
  builtinFieldKindRegistry,
  DEFAULT_RUNTIME_LIMITS,
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewConfig,
  type ViewInstance,
  type ViewSource,
} from '../src/index.js';
import { autoRunMembers } from '../src/model/config.js';
import { AUTO_APPLY_DELAY_MS, autoApplyDue } from '../src/runtime/autoApply.js';
import { comparePending } from '../src/runtime/pending.js';
import { DataViewRuntime } from '../src/runtime/viewRuntime.js';
import { RecordDataViewRuntime } from '../src/runtime/recordRuntime.js';
import { RequestRunner } from '../src/runtime/requestRunner.js';
import { recordSource } from '../src/runtime/source.js';
import {
  analysisConfig,
  dashboardConfig,
  overviewDefinition,
  ordersDefinition,
  recordConfig,
  testEnvironment,
  testLabels,
  testSource,
  resourcesOf,
} from './fixtures.js';
import {
  FilterOperator,
  AggregationGroupType,
} from '@ahoo-wang/wow-client/dsl';

/** An analysis runtime on the test clock, with auto-apply switched on. */
function analysis(source: ViewSource = testSource()) {
  const clock = testEnvironment();
  const runtime = new DataViewRuntime({
    id: 'analysis-1',
    definition: ordersDefinition(),
    config: analysisConfig(),
    title: 'By warehouse',
    scope: 'personal',
    saved: null,
    kinds: builtinFieldKindRegistry,
    limits: DEFAULT_RUNTIME_LIMITS,
    environment: clock.environment,
    source: recordSource(source),
    runner: new RequestRunner(),
    labels: testLabels(),
  });
  runtime.apply();
  runtime.setAutoApply(true);
  return { runtime, clock, source };
}

/** One edit to the question that the definition admits: fewer groups. */
const topFive = (): Partial<AnalysisViewConfig> => ({ limit: 5 });

describe('改了就跑: the analysis runs again on its own', () => {
  it('runs the draft a moment after its question changed, not before', () => {
    const { runtime, clock, source } = analysis();
    const runs = () => vi.mocked(source.aggregate).mock.calls.length;
    const before = runs();

    runtime.edit(topFive());
    expect(runs()).toBe(before);
    clock.advance(AUTO_APPLY_DELAY_MS - 1);
    expect(runs()).toBe(before);
    clock.advance(1);

    expect(runs()).toBe(before + 1);
    expect(runtime.getSnapshot().applied).toEqual(runtime.getSnapshot().draft);
    expect(clock.timers).toBe(0);
  });

  it('merges a burst of edits into one query', () => {
    const { runtime, clock, source } = analysis();
    const before = vi.mocked(source.aggregate).mock.calls.length;

    runtime.edit(topFive());
    clock.advance(200);
    runtime.edit({ limit: 7 });
    clock.advance(200);
    runtime.edit({ limit: 8 });
    clock.advance(AUTO_APPLY_DELAY_MS);

    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before + 1);
    expect(runtime.getSnapshot().applied).toMatchObject({ limit: 8 });
  });

  it('waits while the range changed: the conditions are Apply’s (D20)', () => {
    const { runtime, clock, source } = analysis();
    const before = vi.mocked(source.aggregate).mock.calls.length;

    runtime.edit({
      ...topFive(),
      filter: {
        op: 'and',
        children: [
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'SH' },
        ],
      },
    });
    clock.advance(AUTO_APPLY_DELAY_MS * 2);

    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);
    expect(clock.timers).toBe(0);
    // Apply runs the whole draft, conditions and question together.
    runtime.apply();
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before + 1);
  });

  it('never runs a draft the definition refuses', () => {
    const { runtime, clock, source } = analysis();
    const before = vi.mocked(source.aggregate).mock.calls.length;

    runtime.edit({
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'nowhere',
          alias: 'nowhere',
        },
      ],
    });
    clock.advance(AUTO_APPLY_DELAY_MS * 2);

    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);
  });

  it('stops when switched off, and when the draft is reverted or applied by hand', () => {
    const { runtime, clock, source } = analysis();
    const before = vi.mocked(source.aggregate).mock.calls.length;

    runtime.edit(topFive());
    runtime.setAutoApply(false);
    clock.advance(AUTO_APPLY_DELAY_MS * 2);
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);
    expect(runtime.getSnapshot().autoApply).toBe(false);

    // Switched back on with the edit still waiting, it runs.
    runtime.setAutoApply(true);
    clock.advance(AUTO_APPLY_DELAY_MS);
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before + 1);

    // Applied by hand before the moment comes: nothing is due any more.
    runtime.edit({ limit: 3 });
    runtime.apply();
    expect(clock.timers).toBe(0);
    clock.advance(AUTO_APPLY_DELAY_MS);
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before + 2);

    runtime.dispose();
  });

  it('runs nothing of a kind whose model declares no question', () => {
    // Which members run on their own is declared beside the config types
    // (`autoRunMembers`); a record view declares none, so the switch on
    // arms nothing, and its edits wait for the press as they always did.
    expect(autoRunMembers('record')).toEqual([]);
    const clock = testEnvironment();
    const source = testSource();
    const runtime = new RecordDataViewRuntime({
      id: 'record-1',
      definition: ordersDefinition(),
      config: recordConfig(),
      title: 'Orders',
      scope: 'personal',
      saved: null,
      kinds: builtinFieldKindRegistry,
      limits: DEFAULT_RUNTIME_LIMITS,
      environment: clock.environment,
      source: recordSource(source),
      runner: new RequestRunner(),
      labels: testLabels(),
    });
    runtime.apply();
    runtime.setAutoApply(true);
    const before = vi.mocked(source.paged).mock.calls.length;

    runtime.edit({ pageSize: 5 });
    clock.advance(AUTO_APPLY_DELAY_MS * 2);

    expect(vi.mocked(source.paged).mock.calls.length).toBe(before);
    expect(clock.timers).toBe(0);
    expect(runtime.getSnapshot().autoApply).toBe(true);
    runtime.dispose();
  });

  it('is a preference a dashboard keeps too, and arms nothing with', async () => {
    const store = new MemoryViewStore({ instances: [] });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
        testSource(),
      ),
      store,
    });
    const instance = await store.create(
      {
        definitionId: 'overview',
        title: 'Overview',
        scope: 'personal',
        config: dashboardConfig(),
      },
      { requestId: 'r' },
    );
    const runtime = await engine.open(instance.id);
    expect(runtime.getSnapshot().autoApply).toBe(false);
    runtime.setAutoApply(true);
    expect(runtime.getSnapshot().autoApply).toBe(true);
    expect(autoRunMembers('dashboard')).toEqual([]);
    runtime.dispose();
  });

  it('reads whether a draft is due from what changed', () => {
    const applied = analysisConfig();
    const due = (draft: AnalysisViewConfig, autoApply = true) =>
      autoApplyDue({ draft, applied, issues: [], autoApply });
    expect(due(applied)).toBe(false);
    expect(due(analysisConfig(topFive()))).toBe(true);
    // A layout is presentation: nothing to run.
    expect(due(analysisConfig({ layout: 'chart' }))).toBe(false);
    expect(due(analysisConfig(topFive()), false)).toBe(false);
    // A question member and the range together: the range holds it all.
    expect(
      due(
        analysisConfig({
          ...topFive(),
          filter: {
            op: 'and',
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'SH' },
            ],
          },
        }),
      ),
    ).toBe(false);
    // A record draft is never due: its kind declares no question.
    expect(
      autoApplyDue({
        draft: recordConfig({ pageSize: 5 }),
        applied: recordConfig(),
        issues: [],
        autoApply: true,
      }),
    ).toBe(false);
    expect(
      autoApplyDue({
        draft: analysisConfig(topFive()),
        applied,
        issues: [{ code: 'x', severity: 'error', path: [] }],
        autoApply: true,
      }),
    ).toBe(false);
  });
});

/** The analysis as another writer saved it: what 「重新载入」 hands `adoptSaved`. */
function stored(config: AnalysisViewConfig): ViewInstance {
  return {
    id: 'analysis-1',
    definitionId: 'orders',
    title: 'By warehouse',
    scope: 'personal',
    revision: '9',
    config,
  };
}

describe('改了就跑: a view reloaded from the store (#9067)', () => {
  it('runs the adopted question as an edit to it would, with auto-apply on', () => {
    const { runtime, clock, source } = analysis();
    const before = vi.mocked(source.aggregate).mock.calls.length;

    runtime.adoptSaved(stored(analysisConfig(topFive())));
    clock.advance(AUTO_APPLY_DELAY_MS);

    const state = runtime.getSnapshot();
    expect(state.dirty).toBe(false);
    expect(state.applied).toMatchObject({ limit: 5 });
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before + 1);
    expect(clock.timers).toBe(0);
  });

  it('keeps the applied question when the adopted one is refused, as revert does', () => {
    const { runtime, clock, source } = analysis();
    const applied = runtime.getSnapshot().applied;
    const before = vi.mocked(source.aggregate).mock.calls.length;

    runtime.adoptSaved(
      stored(
        analysisConfig({
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'nowhere',
              alias: 'nowhere',
            },
          ],
        }),
      ),
    );
    clock.advance(AUTO_APPLY_DELAY_MS * 2);

    expect(runtime.getSnapshot().applied).toBe(applied);
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);
  });

  it('stops the run an earlier edit armed when the adopted config changed its range', () => {
    const { runtime, clock, source } = analysis();
    const applied = runtime.getSnapshot().applied;
    const before = vi.mocked(source.aggregate).mock.calls.length;
    runtime.edit(topFive());
    expect(clock.timers).toBe(1);

    // The range is Apply's (D20): the adopted config waits for it.
    runtime.adoptSaved(
      stored(
        analysisConfig({
          ...topFive(),
          filter: {
            op: 'and',
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'SH' },
            ],
          },
        }),
      ),
    );
    clock.advance(AUTO_APPLY_DELAY_MS * 2);

    expect(runtime.getSnapshot().applied).toBe(applied);
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);
    expect(clock.timers).toBe(0);
  });

  it('leaves the adopted question waiting for Apply with auto-apply off, and says it waits', () => {
    const { runtime, clock, source } = analysis();
    runtime.setAutoApply(false);
    const applied = runtime.getSnapshot().applied;
    const before = vi.mocked(source.aggregate).mock.calls.length;

    runtime.adoptSaved(stored(analysisConfig(topFive())));
    clock.advance(AUTO_APPLY_DELAY_MS * 2);

    const state = runtime.getSnapshot();
    expect(state.applied).toBe(applied);
    expect(vi.mocked(source.aggregate).mock.calls.length).toBe(before);
    // What the 正在显示 band and the Apply dot read: the rows on screen do
    // not answer the draft.
    expect(
      comparePending(state.draft, state.applied, state.issues).pending,
    ).toBe(true);
  });
});

describe('the auto-run preference', () => {
  it('is the user’s per definition, kept beside the order and the default', async () => {
    const store = new MemoryViewStore({ instances: [] });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => testSource()),
      store,
    });
    expect((await engine.preferences('orders')).autoRun).toBeUndefined();

    const off = await engine.setAutoRun('orders', false);
    expect(off.autoRun).toBe(false);
    expect((await store.getPreferences('orders')).autoRun).toBe(false);

    const on = await engine.setAutoRun('orders', true);
    expect(on).toMatchObject({
      autoRun: true,
      order: [],
      defaultInstanceId: null,
    });
  });
});
