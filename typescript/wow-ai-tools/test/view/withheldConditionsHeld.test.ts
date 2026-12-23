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
import { AggregationGroupType } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { builtinFieldKindRegistry } from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewConfig,
  DataViewDefinition,
  FilterTree,
  RecordViewConfig,
} from '@ahoo-wang/wow-view-engine';
import {
  conditionLines,
  maskMetrics,
  withheldInView,
  withheldPaths,
} from '../../src/view/withheldConditions.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import { analysisConfig, recordConfig } from '../fixtures.js';
import {
  engineOf,
  is,
  orders,
  PHONE,
  PRICE,
  toolsOver,
  WITHHELD,
} from './withheldOrdersFixture.js';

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
    const { maskHaving } = await import('../../src/view/withheldConditions.js');
    const condition = (metric: string) => ({
      type: 'condition',
      metric,
      operator: 'gt',
      value: PRICE,
    });
    const shown = maskHaving(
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

  const plainTop = { type: 'count', alias: 'top' } as ToolJsonObject;

  it('is not left on a name a tool gives to a plain metric', async () => {
    const { runtime, call } = asked();
    const { question } = (await call('view_inspect')) as {
      question: { metrics: ToolJsonObject[]; having: ToolJsonObject };
    };
    const metrics = [question.metrics[0]!, plainTop];
    const before = draftOf(runtime);
    // Kept by saying nothing of it, or sent back as it was shown.
    for (const having of [undefined, question.having]) {
      const refused = await call('view_query', {
        analysis: { metrics, ...(having ? { having } : {}) },
      });
      expect(refused).toMatchObject({ ok: false, code: 'forbidden' });
      expect(refused.message).toContain('"top"');
      expect(JSON.stringify(refused)).not.toContain(String(PRICE));
    }
    expect(draftOf(runtime)).toBe(before);
    // Refused before a cleanup has run: it says that nothing was changed.
    const untouched = runtime.getSnapshot();
    expect(
      await call('view_query', {
        removeUnavailable: true,
        analysis: { metrics },
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    expect(runtime.getSnapshot()).toBe(untouched);
    // With a having of its own the name is free, and one equal to the value
    // held is answered as any other.
    for (const value of [PRICE, 1]) {
      expect(
        await asked().call('view_query', {
          analysis: { metrics, having: over('top', value) },
        }),
      ).toMatchObject({ ok: true });
    }
  });

  it.each([
    ['none', []],
    [
      'one worked out from a plain one',
      [
        { type: 'count', alias: 'n' },
        {
          type: 'derived',
          alias: 'top',
          expression: { type: 'metric', metric: 'n' },
        },
      ],
    ],
  ])('is judged by what its name is left to: %s', async (_what, metrics) => {
    const { unmaskedHavingRefusal } =
      await import('../../src/view/withheldToken.js');
    const before = draftOf(asked().runtime);
    const withholds = withheldPaths(definition);
    const after = { ...before, metrics } as unknown as AnalysisViewConfig;
    expect(unmaskedHavingRefusal(before, after, withholds)).toMatchObject({
      code: 'forbidden',
    });
    expect(unmaskedHavingRefusal(before, before, withholds)).toBeUndefined();
  });

  it('may be about another withheld metric, and loses its metric only with it', async () => {
    const { runtime, call } = asked();
    const [theirs, top] = draftOf(runtime).metrics;
    // The metric taken out alone leaves a having that names none.
    expect(
      await call('view_query', { analysis: { metrics: [theirs] as never } }),
    ).toMatchObject({ ok: false });
    expect(draftOf(runtime).metrics).toHaveLength(2);
    const lowest = { ...top, function: 'max', label: 'Highest' };
    expect(
      await call('view_query', {
        analysis: {
          metrics: [{ type: 'count', alias: 'theirs' }, lowest] as never,
        },
      }),
    ).toMatchObject({ ok: true });
    expect(
      ((await call('view_inspect')).question as ToolJsonObject).having,
    ).toMatchObject({ operands: [{ metric: 'top', withheld: true }, {}] });
  });

  it('is shown once the user puts it on a field everybody may read', async () => {
    const { runtime, call } = asked();
    await call('view_inspect');
    runtime.edit({
      metrics: [draftOf(runtime).metrics[0], plainTop],
    } as never);
    expect(
      ((await call('view_inspect')).question as ToolJsonObject).having,
    ).toMatchObject({ operands: [{ metric: 'top', value: PRICE }, {}] });
  });

  it.each([
    ['no list', undefined],
    ['an object', {}],
    ['a list of nothing', [null]],
    ['one worked out from nothing', [{ type: 'derived', alias: 'x' }]],
  ])('is put right where its metrics are stored as %s', async (_w, metrics) => {
    const { runtime, call } = asked();
    runtime.edit({ metrics, having: undefined } as never);
    expect(
      await call('view_query', {
        analysis: { metrics: [{ type: 'count', alias: 'n' }] },
      }),
    ).toMatchObject({ ok: true });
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
  it('is answered alike whether the value is the one held or not', async () => {
    const said = async (value: string) => {
      const { call } = recordOver(
        orders({ sensitivity: pii }),
        tree(leaf('contact', PHONE)),
      );
      return call('view_query', {
        filter: { mode: 'merge', conditions: [leaf('contact', value)] },
      });
    };
    const [right, wrong] = [await said(PHONE), await said('139')];
    // What the rows say is the data's to say.
    expect([right!.note, right!.warnings]).toEqual([
      wrong!.note,
      wrong!.warnings,
    ]);
    expect(right!.note).toContain('contact');
  });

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
  /** The same, the entries of its lines withholding nothing either. */
  const plainLines = {
    ...other,
    fields: other.fields.map(field =>
      field.name === 'lines'
        ? {
            ...field,
            elements: field.elements!.map(({ name, label, kind }) => ({
              name,
              label,
              kind,
            })),
          }
        : field,
    ),
  } as DataViewDefinition;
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

  it.each([
    ['of a field', is('contact', PHONE), 'contact'],
    [
      'of an entry of an array',
      tree({
        field: 'lines',
        operator: 'element-match',
        value: tree(leaf('lines.buyer', PHONE)),
      }),
      'lines',
    ],
  ])(
    'is not opened where the scope holds one %s',
    async (_of, scope, named) => {
      const { navigate, call } = await from(tree(), scope, plainLines);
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
          `${named} is withheld in "orders" and would be shown in "other"`,
        );
        expect(refused.error ?? refused.message).toContain('only the user');
        expect(JSON.stringify(refused)).not.toContain(PHONE);
      }
      expect(navigate).not.toHaveBeenCalled();
    },
  );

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

describe('where else a withheld value is written', () => {
  const definition = orders({ sensitivity: pii });

  it('is hidden in the name a saved view was given, wherever it is open', async () => {
    const { engine, runtime } = recordOver(
      definition,
      tree(leaf('contact', PHONE)),
      `Orders · ${PHONE}`,
    );
    await engine.save(runtime);
    const call = toolsOver(engine, runtime);
    const answers = [
      await call('view_inspect'),
      await call('view_inspect', { targetId: 'nope' }),
    ];
    expect(runtime.getSnapshot().title).toContain(PHONE);
    expect(JSON.stringify(answers)).not.toContain(PHONE);
    // A name that repeats none is the view's.
    await engine.rename(runtime.getSnapshot().saved!.id, 'VIP');
    expect(((await call('view_inspect')).target as ToolJsonObject).title).toBe(
      'VIP',
    );
  });

  it.each([
    [{ field: 'price', operator: 'eq', value: PRICE }, 'Orders · 918,273'],
    [{ field: 'contact', operator: 'in', value: ['V1'] }, 'Orders · Big One'],
  ])('is hidden in a saved name as it is written out', async (at, title) => {
    const named = orders({
      sensitivity: pii,
      options: [{ value: 'V1', label: 'Big One' }],
    });
    const { engine, runtime, call } = recordOver(named, tree(at), title);
    await engine.save(runtime);
    const { target } = (await call('view_inspect')) as {
      target: ToolJsonObject;
    };
    expect(target.title).toBe('Orders');
  });

  it('is hidden in the metrics a definition declares', async () => {
    const declared = {
      ...definition,
      metrics: [
        {
          name: 'vip',
          metric: {
            type: 'count',
            alias: 'vip',
            filter: {
              op: 'and',
              operands: [
                { op: 'eq', field: 'contact', value: PHONE },
                { op: 'eq', field: 'warehouse', value: 'CN' },
              ],
            },
          },
        },
      ],
    } as unknown as DataViewDefinition;
    const { call } = recordOver(declared, tree());
    const schema = await call('catalog_discover', {
      action: 'view_schema',
      definitionId: 'orders',
    });
    expect(schema.ok).toBe(true);
    expect(JSON.stringify(schema)).not.toContain(PHONE);
    expect(JSON.stringify(schema)).toContain('"CN"');
  });

  it('is hidden in a declared metric where the definition does not list the field', async () => {
    const declared = {
      ...definition,
      metrics: [
        {
          name: 'unlisted',
          metric: {
            type: 'count',
            alias: 'unlisted',
            filter: {
              op: 'or',
              operands: [
                { op: 'eq', field: 'hiddenNote', value: 'N-901' },
                {
                  op: 'element-match',
                  field: 'lines',
                  predicate: { op: 'gt', field: 'cost', value: 9902 },
                },
                { op: 'eq', field: 'warehouse', value: 'CN' },
              ],
            },
          },
        },
      ],
    } as unknown as DataViewDefinition;
    const { call } = recordOver(declared, tree());
    const text = JSON.stringify(
      await call('catalog_discover', {
        action: 'view_schema',
        definitionId: 'orders',
      }),
    );
    expect(text).not.toContain('N-901');
    expect(text).not.toContain('9902');
    expect(text).toContain('"CN"');
  });

  it('is shown in a declared metric on an element field the definition lists', async () => {
    const declared = {
      ...definition,
      fields: [
        ...definition.fields,
        {
          name: 'parcels',
          label: 'Parcels',
          kind: 'array',
          elements: [{ name: 'sku', label: 'SKU', kind: 'string' }],
        },
      ],
      metrics: [
        {
          name: 'mugs',
          metric: {
            type: 'count',
            alias: 'mugs',
            filter: {
              op: 'element-match',
              field: 'parcels',
              predicate: { op: 'eq', field: 'sku', value: 'MUG-7' },
            },
          },
        },
      ],
    } as unknown as DataViewDefinition;
    const { call } = recordOver(declared, tree());
    const text = JSON.stringify(
      await call('catalog_discover', {
        action: 'view_schema',
        definitionId: 'orders',
      }),
    );
    expect(text).toContain('MUG-7');
  });

  it('is in no message of a source that repeats the query', async () => {
    const { withheldSafeError: guardedRead } =
      await import('../../src/view/withheldConditions.js');
    const { signal } = new AbortController();
    const failing = () => Promise.reject(new Error(`no: contact = ${PHONE}`));
    const held = recordOver(definition, tree(leaf('contact', PHONE))).runtime;
    const read = await guardedRead(failing, { view: held }, signal);
    expect(read).toMatchObject({ error: { ok: false, code: 'failed' } });
    expect(JSON.stringify(read)).not.toContain(PHONE);
    // One whose view holds none is handed on as it is.
    const plain = recordOver(definition, tree(leaf('warehouse', 'CN'))).runtime;
    await expect(guardedRead(failing, { view: plain }, signal)).rejects.toThrow(
      'no:',
    );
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

  it('is a field of an entry of a withheld array', () => {
    const base = orders({});
    const definition: DataViewDefinition = {
      ...base,
      fields: base.fields.map(field =>
        field.name === 'lines' ? { ...field, sensitivity: pii } : field,
      ),
    };
    const withholds = withheldPaths(definition);
    expect(['lines', 'lines.sku', 'warehouse'].map(withholds)).toEqual([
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
      maskMetrics(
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
      await import('../../src/view/manageViewExec.js');
    const { resolveManageEffect } =
      await import('../../src/view/manageViewConfirm.js');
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
    // The list carries the view's config, which the tools judge by; no
    // title repeats the value.
    expect(JSON.stringify(items.map(item => item.title))).not.toContain(PHONE);
    expect(items.map(item => item.title)).toContain(definition.title);
  });
});
