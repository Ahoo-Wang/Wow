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
 * What the assistant can still do with a condition whose value it is not
 * shown: set one and be told so, edit the others beside it, and hear of one
 * that is gone. The mask itself is never a value, and what was withheld
 * stays so whatever is edited around it.
 */

import { describe, expect, it, vi } from 'vitest';
import {
  AggregationGroupType,
  type ToolJsonObject,
} from '@ahoo-wang/wow-client/dsl';
import { builtinFieldKindRegistry } from '../../src/filter/index.js';
import type {
  AnalysisViewConfig,
  DashboardField,
  DashboardViewConfig,
  DataViewDefinition,
  FilterNode,
  FilterTree,
  RecordViewConfig,
  ViewEngine,
} from '../../src/index.js';
import {
  conditionLines,
  shownMetrics,
  withheldInView,
  withheldPaths,
} from '../../src/tools/shownConditions.js';
import { REDACTED_VALUE } from '../../src/tools/redact.js';
import { analysisConfig, recordConfig } from '../fixtures.js';
import {
  engineOf,
  is,
  orders,
  PHONE,
  PRICE,
  toolsOver,
  WITHHELD,
} from './withheldFixture.js';

const tree = (...children: unknown[]): FilterTree =>
  ({ op: 'and', children }) as unknown as FilterTree;
const leaf = (field: string, value: unknown) =>
  ({ field, operator: 'eq', value }) as ToolJsonObject;
const pii = { level: 'pii', comparable: true } as const;

/** A record view of `definition` narrowed by `filter`, and the tools over it. */
function recordOver(
  definition: DataViewDefinition,
  filter: FilterTree,
  title = 'Orders',
) {
  const engine = engineOf(definition);
  const runtime = engine.create('orders', {
    title,
    audience: 'personal',
    config: recordConfig({ filter }),
  });
  return { engine, runtime, call: toolsOver(engine, runtime) };
}

function analysisOver(
  definition: DataViewDefinition,
  config: Partial<AnalysisViewConfig>,
) {
  const engine = engineOf(definition);
  const runtime = engine.create('orders', {
    title: 'Amounts',
    audience: 'personal',
    config: analysisConfig(config),
  });
  return { engine, runtime, call: toolsOver(engine, runtime) };
}

describe.each(WITHHELD)('a condition on a field %s', (_how, definition) => {
  it('is set, and said to be set without its value', async () => {
    const { runtime, call } = recordOver(definition, tree());
    const set = await call('view_query', {
      filter: { conditions: [leaf('contact', PHONE)] },
    });
    expect(set).toMatchObject({
      ok: true,
      note: expect.stringContaining('contact is set as given'),
    });
    expect(set.warnings).toBeUndefined();
    expect(JSON.stringify(set)).not.toContain(PHONE);
    expect(runtime.getSnapshot().applied.filter.children).toEqual([
      leaf('contact', PHONE),
    ]);
  });

  it('keeps its value while another beside it is edited', async () => {
    const { runtime, call } = recordOver(
      definition,
      tree(leaf('contact', PHONE), leaf('warehouse', 'CN')),
    );
    const merged = await call('view_query', {
      filter: { mode: 'merge', conditions: [leaf('warehouse', 'HK')] },
    });
    expect(merged.ok).toBe(true);
    expect(JSON.stringify(merged)).not.toContain('contact');
    expect(runtime.getSnapshot().applied.filter.children).toEqual([
      leaf('contact', PHONE),
      leaf('warehouse', 'HK'),
    ]);
  });

  it.each([
    ['one value', REDACTED_VALUE],
    ['a list', [REDACTED_VALUE]],
    ['a reference', { items: [{ id: REDACTED_VALUE, label: 'x' }] }],
  ])('is refused the mask as %s, and says the way out', async (_as, value) => {
    const { runtime, call } = recordOver(
      definition,
      tree(leaf('contact', PHONE)),
    );
    const before = runtime.getSnapshot().applied;
    for (const filter of [
      { conditions: [leaf('contact', value)] },
      {
        mode: 'merge',
        op: 'or',
        conditions: [
          { op: 'and', children: [leaf('contact', value)] },
          leaf('warehouse', 'CN'),
        ],
      },
    ] as ToolJsonObject[]) {
      const refused = await call('view_query', { filter });
      expect(refused).toMatchObject({ ok: false, code: 'invalid_arguments' });
      expect(refused.error ?? refused.message).toContain('"contact"');
      expect(refused.hint).toContain('merge');
      expect(JSON.stringify(refused)).not.toContain(PHONE);
    }
    expect(runtime.getSnapshot().applied).toBe(before);
  });

  it.each([
    ['replaced', { filter: { conditions: [leaf('warehouse', 'CN')] } }],
    ['cleared', { clearFilter: true }],
  ])(
    'is named, not shown, when the filter is %s',
    async (_how2, patch: ToolJsonObject) => {
      const { call } = recordOver(
        definition,
        tree(leaf('contact', PHONE), leaf('warehouse', 'HK')),
      );
      const answer = await call('view_query', patch);
      expect(answer.ok).toBe(true);
      expect(answer.warnings).toEqual([
        expect.stringContaining('The condition in force on contact was taken'),
      ]);
      expect(JSON.stringify(answer)).not.toContain(PHONE);
    },
  );

  it('reads alike for one value and for a list', async () => {
    const said = async (value: unknown) => {
      const { call } = recordOver(
        definition,
        tree({ field: 'contact', operator: 'in', value }),
      );
      const seen = await call('view_inspect');
      return (seen.query as ToolJsonObject).appliedFilterSummary;
    };
    expect(await said([PHONE, 'x', 'y'])).toEqual(await said([PHONE]));
  });

  it('is left out of the issues a query is refused with', async () => {
    const closed: DataViewDefinition = {
      ...definition,
      fields: definition.fields.map(field =>
        field.name === 'contact'
          ? {
              ...field,
              kind: 'enum' as const,
              options: [{ value: 'a', label: 'A' }],
            }
          : field,
      ),
    };
    const { call } = recordOver(
      closed,
      tree({ field: 'contact', operator: 'in', value: [PHONE] }),
    );
    const refused = await call('view_query', {
      filter: { mode: 'merge', conditions: [leaf('warehouse', 'CN')] },
    });
    expect(refused).toMatchObject({ ok: false, code: 'validation_failed' });
    expect((refused.issues as ToolJsonObject[])[0]!.code).toBe(
      'filter.value.unknown-option',
    );
    expect(JSON.stringify(refused)).not.toContain(PHONE);
  });

  it('names no view opened from it, once taken off and where it is saved', async () => {
    const { runtime, call } = recordOver(
      definition,
      tree(leaf('contact', PHONE)),
      `Orders · ${PHONE}`,
    );
    const titleNow = async () =>
      ((await call('view_inspect')).target as ToolJsonObject).title;
    expect(await titleNow()).toBe(definition.title);
    await call('view_query', { clearFilter: true });
    expect(await titleNow()).toBe(definition.title);
    expect(runtime.getSnapshot().title).toContain(PHONE);
  });

  it('is named by no question a tool opens from a view it names', async () => {
    const engine = engineOf(definition);
    const runtime = engine.create('orders', {
      title: `Amounts · ${PHONE}`,
      audience: 'personal',
      config: analysisConfig({ filter: is('contact', PHONE) }),
    });
    await expect
      .poll(() => runtime.getSnapshot().query.status, { timeout: 2_000 })
      .toBe('success');
    const follow = vi.fn();
    const call = toolsOver(engine, runtime, { explore: { follow } });
    for (const args of [
      { action: 'focus_group' },
      { action: 'split_by', splitField: 'contact' },
    ] as ToolJsonObject[]) {
      const opened = await call('view_explore', {
        ...args,
        row: { warehouse: 'CN' },
      });
      expect(opened).toMatchObject({ ok: true });
      expect(opened.title).toContain(definition.title);
      expect(JSON.stringify(opened)).not.toContain(PHONE);
    }
    expect(
      JSON.stringify(follow.mock.calls.map(args => args[1])),
    ).not.toContain(PHONE);
  });

  it('picks no group by the mask of one', async () => {
    const { runtime, call } = analysisOver(definition, {
      groups: [{ type: 'terms', field: 'contact', alias: 'who' }],
    } as unknown as Partial<AnalysisViewConfig>);
    await expect
      .poll(() => runtime.getSnapshot().query.status, { timeout: 2_000 })
      .toBe('success');
    expect(
      await call('view_explore', {
        action: 'drill_records',
        row: { who: REDACTED_VALUE, count: 1 },
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
  });

  it('masks 「只保留」 over its metric and one worked out from it', async () => {
    const masked = {
      ...definition,
      ...(definition.access
        ? { access: { scoped: true, maskedColumns: ['contact', 'cost'] } }
        : {}),
      fields: [
        ...definition.fields,
        {
          name: 'cost',
          label: 'Cost',
          kind: 'number',
          ...(definition.access ? {} : { sensitivity: pii }),
        },
      ],
    } as DataViewDefinition;
    const withholds = withheldPaths(masked);
    const { shownHaving } = await import('../../src/tools/shownConditions.js');
    const condition = (metric: string) => ({
      type: 'condition',
      metric,
      operator: 'gt',
      value: PRICE,
    });
    const shown = shownHaving(
      {
        metrics: [
          {
            type: 'numeric',
            alias: 'top',
            function: 'max',
            expression: { type: 'field', field: 'cost' },
          },
          {
            type: 'derived',
            alias: 'half',
            expression: {
              type: 'binary',
              operator: 'divide',
              left: { type: 'metric', metric: 'top' },
              right: { type: 'constant', value: 2 },
            },
          },
          { type: 'count', alias: 'n' },
        ],
        having: {
          type: 'and',
          operands: ['top', 'half', 'gone', 'n'].map(condition),
        },
      } as unknown as AnalysisViewConfig,
      withholds,
    ) as { operands: ToolJsonObject[] };
    expect(shown.operands.map(each => each.withheld === true)).toEqual([
      true,
      true,
      true,
      false,
    ]);
    expect(shown.operands[3]!.value).toBe(PRICE);
    expect(JSON.stringify(shown.operands.slice(0, 3))).not.toContain(
      String(PRICE),
    );
  });
});

describe('a withheld part of an analysis', () => {
  const definition = orders({ sensitivity: pii });
  const over = (metric: string, value: number) => ({
    type: 'condition',
    metric,
    operator: 'gt',
    value,
  });
  const asked = () =>
    analysisOver(definition, {
      metrics: [
        {
          type: 'count',
          alias: 'theirs',
          filter: tree(leaf('contact', PHONE), leaf('warehouse', 'CN')),
        },
        {
          type: 'numeric',
          alias: 'top',
          function: 'max',
          expression: { type: 'field', field: 'price' },
        },
      ],
      having: {
        type: 'and',
        operands: [over('top', PRICE), over('theirs', 4)],
      },
    } as unknown as Partial<AnalysisViewConfig>);
  const draftOf = (runtime: { getSnapshot(): { draft: unknown } }) =>
    runtime.getSnapshot().draft as AnalysisViewConfig;

  it('keeps its value while its metric, or another operand, is edited', async () => {
    const { runtime, call } = asked();
    const { question } = (await call('view_inspect')) as {
      question: {
        metrics: ToolJsonObject[];
        having: { type: string; operands: ToolJsonObject[] };
      };
    };
    const [theirs, top] = question.metrics as [ToolJsonObject, ToolJsonObject];
    const [withheld] = question.having.operands as [ToolJsonObject];
    const edited = await call('view_query', {
      analysis: {
        metrics: [{ ...theirs, alias: 'ours' }, top],
        having: { type: 'and', operands: [withheld, over('ours', 9)] },
      },
    });
    expect(edited).toMatchObject({ ok: true });
    expect(edited.warnings).toBeUndefined();
    expect(JSON.stringify(edited)).not.toContain(PHONE);
    const draft = draftOf(runtime);
    expect(draft.metrics[0]).toMatchObject({
      alias: 'ours',
      filter: tree(leaf('contact', PHONE), leaf('warehouse', 'CN')),
    });
    expect(draft.having).toEqual({
      type: 'and',
      operands: [over('top', PRICE), over('ours', 9)],
    });
  });

  it('marked withheld where none is in force is refused, with the way out', async () => {
    const { runtime, call } = asked();
    const before = runtime.getSnapshot().draft;
    const refused = await call('view_query', {
      analysis: {
        metrics: [
          {
            type: 'count',
            alias: 'n',
            filter: {
              op: 'and',
              children: [{ field: 'contact', operator: 'ne', withheld: true }],
            },
          },
        ],
      },
    });
    expect(refused).toMatchObject({ ok: false, code: 'invalid_arguments' });
    expect(refused.hint).toContain('send back a metric');
    expect(runtime.getSnapshot().draft).toBe(before);
  });

  it('is named when its 「只保留」 is dropped, and said to be set when set', async () => {
    const { call } = asked();
    const dropped = await call('view_query', {
      analysis: { having: over('theirs', 4) },
    });
    expect(dropped).toMatchObject({ ok: true });
    expect(dropped.warnings).toEqual([expect.stringContaining('on top was')]);
    const set = await call('view_query', {
      analysis: { having: over('top', PRICE) },
    });
    expect(set).toMatchObject({
      ok: true,
      note: expect.stringContaining('top is set as given'),
    });
    expect(JSON.stringify([dropped, set])).not.toContain(String(PRICE));
  });
});

describe('a withheld condition given another value', () => {
  it('is said to be set, not to be gone', async () => {
    const { call } = recordOver(
      orders({ sensitivity: pii }),
      tree(leaf('contact', PHONE)),
    );
    const answer = await call('view_query', {
      filter: { mode: 'merge', conditions: [leaf('contact', '139')] },
    });
    expect(answer.note).toContain('contact is set as given');
    expect(JSON.stringify(answer.warnings ?? [])).not.toContain('taken off');
  });

  it('is refused by an operator that is named', async () => {
    const { call } = recordOver(orders({ sensitivity: pii }), tree());
    const refused = await call('view_query', {
      filter: {
        conditions: [
          { field: 'contact', operator: 'frobnicate', value: PHONE },
        ],
      },
    });
    expect((refused.issues as ToolJsonObject[])[0]!.params).toEqual({
      field: 'contact',
      operator: 'frobnicate',
    });
  });
});

describe('a view of other data a tool opens', () => {
  const other = { ...orders({}), id: 'other', title: 'Other' };
  const from = async (
    filter: FilterTree,
    scopeFilter: FilterTree | null,
    target: DataViewDefinition = other,
  ) => {
    const engine = engineOf(orders({ sensitivity: pii }), undefined, [target]);
    const runtime = engine.create('orders', {
      title: 'Amounts',
      audience: 'personal',
      config: analysisConfig({ filter }),
      scopeFilter,
    });
    await expect
      .poll(() => runtime.getSnapshot().query.status, { timeout: 2_000 })
      .toBe('success');
    // Saved, so that nothing unsaved is left behind.
    await engine.save(runtime);
    const navigate = vi.fn();
    return {
      navigate,
      call: toolsOver(engine, runtime, { explore: { navigate } }),
    };
  };
  const drill = {
    action: 'cross_dataset_drill',
    targetDefinitionId: 'other',
    row: { warehouse: 'CN' },
  };

  it('is handed no withheld value on a field that shows it', async () => {
    const { navigate, call } = await from(is('contact', PHONE), null);
    const drilled = await call('view_explore', drill);
    expect(drilled).toMatchObject({ ok: true });
    expect(JSON.stringify(drilled.warnings)).toContain('contact');
    expect(JSON.stringify([drilled, navigate.mock.calls])).not.toContain(PHONE);
  });

  it('is not opened where the scope holds one', async () => {
    const { navigate, call } = await from(tree(), is('contact', PHONE));
    for (const args of [
      drill,
      {
        action: 'open_ad_hoc',
        targetDefinitionId: 'other',
        adHoc: { kind: 'record', config: {} },
      },
    ]) {
      const refused = await call('view_explore', args);
      expect(refused).toMatchObject({ ok: false, code: 'forbidden' });
      expect(refused.error ?? refused.message).toContain(
        'contact is withheld in "orders" and would be shown in "other"',
      );
      expect(refused.error ?? refused.message).toContain('only the user');
      expect(JSON.stringify(refused)).not.toContain(PHONE);
    }
    expect(navigate).not.toHaveBeenCalled();
  });

  it.each([
    [
      'holds one that is withheld there too',
      is('contact', PHONE),
      { ...orders({ sensitivity: pii }), id: 'other', title: 'Other' },
    ],
    [
      'asks only whether there is a value',
      tree({ field: 'contact', operator: 'is-null' }),
      other,
    ],
  ])('is opened where the scope %s', async (_what, scope, target) => {
    const { navigate, call } = await from(tree(), scope, target);
    const drilled = await call('view_explore', drill);
    expect(drilled).toMatchObject({ ok: true });
    expect(JSON.stringify(drilled)).not.toContain(PHONE);
    expect(navigate).toHaveBeenCalledWith(
      expect.objectContaining({ scopeFilter: scope }),
    );
  });

  it('goes by the name it was opened under by a tool', async () => {
    const engine = engineOf(orders({ sensitivity: pii }));
    const first = engine.create('orders', {
      title: 'Orders',
      audience: 'personal',
      config: recordConfig({}),
    });
    let opened = first;
    const follow = vi.fn((config: RecordViewConfig, title: string) => {
      opened = engine.create('orders', {
        title,
        audience: 'personal',
        config,
      });
    });
    await toolsOver(engine, first, { explore: { follow } })('view_explore', {
      action: 'open_ad_hoc',
      targetDefinitionId: 'orders',
      adHoc: {
        kind: 'record',
        title: 'VIP callbacks',
        config: { filter: tree(leaf('contact', PHONE)) } as never,
      },
    });
    const seen = await toolsOver(engine, opened)('view_inspect');
    expect(opened).not.toBe(first);
    expect((seen.target as ToolJsonObject).title).toBe('VIP callbacks');
    expect(JSON.stringify(seen)).not.toContain(PHONE);
  });
});

describe('what stands for a withheld field', () => {
  it('is a search that looks in one, and not one that does not', async () => {
    const searching = (searchFields: string[]): DataViewDefinition => {
      const base = orders({ sensitivity: pii });
      return {
        ...base,
        fields: [
          ...base.fields.filter(field => field.kind !== 'search'),
          { name: 'find', label: 'Find', kind: 'search', searchFields },
        ],
      };
    };
    const asked = async (searchFields: string[]) => {
      const { runtime, call } = recordOver(searching(searchFields), tree());
      const set = await call('view_query', { search: PHONE });
      const seen = (await call('view_inspect')).query as {
        search: string;
        appliedFilterSummary: string[];
      };
      const masked = await call('view_query', { search: REDACTED_VALUE });
      const after = JSON.stringify(runtime.getSnapshot().applied.filter);
      return { set, seen, masked, keeps: after.includes(PHONE) };
    };
    const hidden = await asked(['warehouse', 'contact']);
    expect(hidden.seen.search).toBe(REDACTED_VALUE);
    expect(hidden.masked).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
    });
    expect(hidden.keeps).toBe(true);
    expect(JSON.stringify(hidden)).not.toContain(PHONE);
    const said = await asked(['warehouse']);
    expect(said.seen.search).toBe(PHONE);
    // On a field that is shown, the mask's text is a text like any other.
    expect(said.masked.ok).toBe(true);
    expect(said.keeps).toBe(false);
    expect(said.seen.appliedFilterSummary.join()).toContain(PHONE);
  });

  it('is a field of an entry of a withheld array, and one the view has not', () => {
    const base = orders({});
    const definition: DataViewDefinition = {
      ...base,
      fields: base.fields.map(field =>
        field.name === 'lines' ? { ...field, sensitivity: pii } : field,
      ),
    };
    const withholds = withheldPaths(definition);
    expect(['lines', 'lines.sku', 'gone', 'warehouse'].map(withholds)).toEqual([
      true,
      true,
      true,
      false,
    ]);
  });

  it('is a joined column its access masks, and a name that says a credential', () => {
    const withholds = withheldPaths(
      orders(
        {},
        {
          access: {
            scoped: true,
            joinMasks: [{ join: 'buyer', columns: ['contact'] }],
          } as unknown as DataViewDefinition['access'],
        },
      ),
    );
    expect(withholds('contact')).toBe(true);
    const named = orders({ name: 'apiToken' });
    expect(withheldPaths(named)('apiToken')).toBe(true);
  });

  it('is masked in an element’s own filter', async () => {
    const base = orders({});
    const definition: DataViewDefinition = {
      ...base,
      analysis: {
        ...base.analysis!,
        elements: [
          {
            path: 'lines',
            aggregations: [
              {
                field: 'sku',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
              {
                field: 'buyer',
                groups: [AggregationGroupType.TERMS],
                functions: [],
              },
            ],
          },
        ],
      } as DataViewDefinition['analysis'],
    };
    const { call } = analysisOver(definition, {
      elements: [
        {
          path: 'lines',
          filter: tree(leaf('lines.buyer', PHONE), leaf('lines.sku', 'sku-7')),
        },
      ],
      groups: [{ type: 'terms', field: 'lines.sku', alias: 'sku' }],
      metrics: [{ type: 'count', alias: 'n' }],
    } as unknown as Partial<AnalysisViewConfig>);
    const seen = await call('view_inspect');
    expect(JSON.stringify(seen)).not.toContain(PHONE);
    const [element] = (seen.question as ToolJsonObject)
      .elements as ToolJsonObject[];
    expect(element!.filterSummary).toEqual([
      `Buyer is ${REDACTED_VALUE}`,
      expect.stringContaining('sku-7'),
    ]);
  });
});

describe('how a withheld condition is read', () => {
  const definition = orders({ sensitivity: pii });
  const lines = (
    describe: (value: unknown) => {
      text: string;
      value: { kind: 'none' } | { kind: 'text'; value: string };
    },
    node: unknown,
    freeze = false,
  ) => {
    class Kind {
      #seen = 0;
      id = 'string' as const;
      operators = ['eq', 'is-null'];
      defaultOperator = 'eq';
      describe({ leaf: at }: { leaf: { value: unknown } }) {
        this.#seen += 1;
        return describe(at.value);
      }
      editor() {
        return { input: this.#seen < 0 ? 'none' : 'text' };
      }
    }
    const kind = freeze ? Object.freeze(new Kind()) : new Kind();
    const kinds = new Map(builtinFieldKindRegistry);
    kinds.set('string', kind as never);
    return conditionLines(
      definition.fields,
      tree(node),
      kinds,
      withheldInView(definition),
    );
  };

  it.each([false, true])('asks a host’s kind as it is (frozen: %s)', frozen => {
    const own = (value: unknown) => ({
      text: `is ${String(value)}`,
      value: { kind: 'text' as const, value: String(value) },
    });
    expect(lines(own, leaf('contact', PHONE), frozen)).toEqual([
      `Contact is ${REDACTED_VALUE}`,
    ]);
    expect(lines(own, leaf('status', 'CN'), frozen)).toEqual(['is CN']);
  });

  it('takes no value out of a kind’s words, whatever it calls the value', () => {
    const own = (value: unknown) => ({
      text: `nothing but ${String(value)}`,
      value: { kind: 'none' as const },
    });
    const [line] = lines(own, leaf('contact', PHONE));
    expect(line).toBe('Contact is');
  });

  it('says a stored filter that is no tree as nothing asked', () => {
    const withholds = withheldPaths(definition);
    expect(
      shownMetrics(
        [
          { alias: 'a', filter: {} },
          { alias: 'b', filter: { contact: PHONE } },
        ],
        withholds,
      ),
    ).toEqual([
      { alias: 'a', filter: {} },
      { alias: 'b', filter: null },
    ]);
  });
});

describe('a view saved by a tool from a withheld group', () => {
  it('is stored under its definition’s name, as the user is shown', async () => {
    const definition = orders({ sensitivity: pii });
    const { engine, runtime } = recordOver(
      definition,
      tree(leaf('contact', PHONE)),
      `Orders · ${PHONE}`,
    );
    const { executeManageAction } =
      await import('../../src/tools/manageViewExec.js');
    const { resolveManageEffect } =
      await import('../../src/tools/manageViewConfirm.js');
    const entry = {
      targetId: 'it',
      binding: { kind: 'record', engine, runtime },
    } as never;
    const args = { action: 'save' };
    const { signal } = new AbortController();
    const effect = await resolveManageEffect(engine, entry, args, signal);
    expect(effect).toMatchObject({
      ok: true,
      effect: { newTitle: definition.title },
    });
    const saved = await executeManageAction(
      'save',
      args,
      entry,
      engine,
      signal,
    );
    expect(saved).toMatchObject({ ok: true, title: definition.title });
    const { items } = await engine.list('orders');
    expect(JSON.stringify(items)).not.toContain(PHONE);
    expect(runtime.getSnapshot().saved?.title).toBe(definition.title);
  });
});

describe('a board’s filter wired to a withheld field', () => {
  const board = (more: object = {}) =>
    ({
      fields: [
        { name: 'who', label: 'Who', kind: 'string' } as DashboardField,
        { name: 'where', label: 'Where', kind: 'string' } as DashboardField,
      ],
      fixed: is('who', PHONE),
      panels: [
        {
          id: 'p1',
          kind: 'view',
          instanceId: 'system:orders:all',
          bindings: [
            { dashboardField: 'who', panelField: 'contact' },
            { dashboardField: 'where', panelField: 'warehouse' },
          ],
          layout: { x: 0, y: 0, w: 6, h: 4 },
        },
      ],
      ...more,
    }) as unknown as Partial<DashboardViewConfig>;

  const openBoard = async (
    config: Partial<DashboardViewConfig>,
    definition = orders({ sensitivity: pii }),
  ) => {
    const engine: ViewEngine = engineOf(definition, config);
    const runtime = await engine.open('b1');
    if (runtime.kind !== 'dashboard') throw new Error('expected dashboard');
    await expect
      .poll(() => runtime.wiredFields('where').every(wire => wire.definition), {
        timeout: 2_000,
      })
      .toBe(true);
    return { engine, runtime, call: toolsOver(engine, runtime) };
  };

  it.each([
    [
      'unbound',
      {
        action: 'manage_filter',
        filterSpec: { op: 'unbind', name: 'who', panelId: 'p1' },
      },
    ],
    ['left without its panel', { action: 'remove_panel', panelId: 'p1' }],
  ])('stays withheld once %s', async (_how, edit: ToolJsonObject) => {
    const { runtime, call } = await openBoard(board());
    const set = await call('dashboard_control', {
      action: 'set_filter',
      filterName: 'who',
      filterValue: [PHONE],
    });
    expect(set).toMatchObject({
      ok: true,
      value: REDACTED_VALUE,
      note: expect.stringContaining('not shown back'),
    });
    expect(await call('dashboard_control', edit)).toMatchObject({ ok: true });
    expect(runtime.wiredFields('who')).toEqual([]);
    const answers = [
      await call('view_inspect'),
      await call('dashboard_control', {
        action: 'set_filter',
        filterName: 'where',
        filterValue: ['CN'],
      }),
      await call('field_lookup_values', { field: 'who' }),
    ];
    expect(JSON.stringify(answers)).not.toContain(PHONE);
    expect(answers[1]).toMatchObject({ ok: true, value: ['CN'] });
  });

  it('stays withheld when the user takes the wire away between two reads', async () => {
    const { runtime, call } = await openBoard(
      board({ fixed: { op: 'and', children: [] as FilterNode[] } }),
    );
    await call('view_inspect');
    runtime.setFilterValue('who', [PHONE]);
    runtime.setBuilding(true);
    runtime.unbindPanels('who', ['p1']);
    expect(runtime.getSnapshot().filters.values.who).toEqual([PHONE]);
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
  });

  it('is withheld while the field it is wired to cannot be read', async () => {
    const { call } = await openBoard(
      board({
        panels: [
          {
            id: 'p1',
            kind: 'view',
            instanceId: 'system:orders:all',
            bindings: [
              { dashboardField: 'who', panelField: 'gone' },
              { dashboardField: 'where', panelField: 'warehouse' },
            ],
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
        ],
      }),
      orders({}),
    );
    expect(JSON.stringify(await call('view_inspect'))).not.toContain(PHONE);
  });

  /** `who` wired to the withheld field on p1 and to a plain one on p2. */
  const twice = () =>
    board({
      panels: ['contact', 'warehouse'].map((panelField, at) => ({
        id: `p${at + 1}`,
        kind: 'view',
        instanceId: 'system:orders:all',
        bindings: [{ dashboardField: 'who', panelField }],
        layout: { x: at * 6, y: 0, w: 6, h: 4 },
      })),
    });

  it('is withheld in every panel it narrows, whatever the field there', async () => {
    const { engine, runtime } = await openBoard(twice());
    const openPanelInWorkbench = vi.fn(async () => true);
    const call = toolsOver(engine, runtime, { openPanelInWorkbench });
    await call('dashboard_control', {
      action: 'set_filter',
      filterName: 'who',
      filterValue: [PHONE],
    });
    await expect
      .poll(
        () =>
          JSON.stringify(runtime.panelRuntime('p2')?.scopeFilter).split(PHONE)
            .length,
        { timeout: 2_000 },
      )
      .toBeGreaterThan(2);
    const seen = await call('view_inspect', { panelId: 'p2' });
    const query = (seen.panelDetail as ToolJsonObject).query as ToolJsonObject;
    expect(query.lockedScopeFilterSummary).toEqual([
      expect.stringContaining(REDACTED_VALUE),
      expect.stringContaining(REDACTED_VALUE),
    ]);
    const refused = [
      await call('dashboard_control', { action: 'open_panel', panelId: 'p2' }),
      await call('view_explore', {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: { kind: 'record', config: {} },
      }),
    ];
    expect(refused.map(answer => answer.code)).toEqual([
      'forbidden',
      'forbidden',
    ]);
    expect(JSON.stringify([seen, refused])).not.toContain(PHONE);
    // Where the panel's own view withholds it too, nothing is shown there.
    expect(
      await call('dashboard_control', { action: 'open_panel', panelId: 'p1' }),
    ).toMatchObject({ ok: true });
    expect(openPanelInWorkbench).toHaveBeenCalledTimes(1);
  });

  const broken = (panelField: string) =>
    board({
      fields: [
        { name: 'who', label: 'Who', kind: 'string', default: ['v-1'] },
        { name: 'where', label: 'Where', kind: 'string' },
      ],
      fixed: is('who', 'v-1'),
      panels: [
        {
          id: 'p1',
          kind: 'view',
          instanceId: 'not-there',
          bindings: [{ dashboardField: 'who', panelField }],
          layout: { x: 0, y: 0, w: 6, h: 4 },
        },
      ],
    });

  it('stays withheld when its panel, never read, is taken off', async () => {
    const { runtime, call } = await openBoard(broken('contact'));
    expect(runtime.panelDefinition('p1')).toBeNull();
    const edited = await call('dashboard_control', {
      action: 'remove_panel',
      panelId: 'p1',
    });
    expect(edited.ok).toBe(true);
    expect(JSON.stringify(await call('view_inspect'))).not.toContain('v-1');
  });

  it('is shown over a panel that cannot be read, where no data withholds the field', async () => {
    const { call } = await openBoard(broken('warehouse'));
    const seen = await call('view_inspect');
    expect((seen.filters as ToolJsonObject[])[0]!.value).toEqual(['v-1']);
    await call('dashboard_control', { action: 'remove_panel', panelId: 'p1' });
    expect(
      ((await call('view_inspect')).filters as ToolJsonObject[])[0]!.value,
    ).toEqual(['v-1']);
  });

  it('stays withheld on the board closed and opened again', async () => {
    const { engine, runtime, call } = await openBoard(board());
    await call('dashboard_control', {
      action: 'manage_filter',
      filterSpec: { op: 'unbind', name: 'who', panelId: 'p1' },
    });
    await engine.save(runtime);
    engine.close(runtime);
    const again = await engine.open('b1');
    expect(again).not.toBe(runtime);
    const seen = await toolsOver(engine, again)('view_inspect');
    expect(seen.fixedScopeSummary).toEqual([`Who is ${REDACTED_VALUE}`]);
  });

  it('is pressed by no masked group, and by one that is shown', async () => {
    const { runtime, call } = await openBoard(
      board({
        fixed: { op: 'and', children: [] as FilterNode[] },
        panels: [
          {
            id: 'p1',
            kind: 'view',
            owned: {
              definitionId: 'orders',
              config: analysisConfig({
                groups: [
                  { type: 'terms', field: 'contact', alias: 'c' },
                  { type: 'terms', field: 'warehouse', alias: 'w' },
                ],
              } as unknown as Partial<AnalysisViewConfig>),
            },
            click: { kind: 'filter', filter: 'who' },
            bindings: [
              { dashboardField: 'who', panelField: 'contact' },
              { dashboardField: 'where', panelField: 'warehouse' },
            ],
            layout: { x: 0, y: 0, w: 6, h: 4 },
          },
        ],
      }),
    );
    await expect
      .poll(() => runtime.panelRuntime('p1')?.getSnapshot().query.status, {
        timeout: 2_000,
      })
      .toBe('success');
    const press = (c: string) =>
      call('dashboard_control', {
        action: 'cross_filter',
        panelId: 'p1',
        row: { c, w: 'CN', count: 1 },
      });
    expect(await press(REDACTED_VALUE)).toMatchObject({
      ok: false,
      code: 'forbidden',
    });
    expect(runtime.getSnapshot().filters.values.who).toBeUndefined();
    const pressed = await press(PHONE);
    expect(pressed).toMatchObject({ ok: true, outcome: { kind: 'set' } });
    expect(JSON.stringify(pressed)).not.toContain(PHONE);
  });

  it('takes no default from the mask', async () => {
    const { call } = await openBoard(board());
    expect(
      await call('dashboard_control', {
        action: 'manage_filter',
        filterSpec: {
          op: 'update',
          name: 'who',
          defaultValue: [REDACTED_VALUE],
        },
      }),
    ).toMatchObject({ ok: false, code: 'invalid_arguments' });
  });
});
