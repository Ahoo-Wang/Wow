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

import { describe, expect, it } from 'vitest';
import {
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DateDiffUnit,
  SensitivityLevel,
  TimeUnit,
} from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  type DashboardDefinition,
  type DashboardPanel,
} from '@ahoo-wang/wow-view-engine';
import {
  MAX_HEADING_LENGTH,
  MAX_MARKDOWN_LENGTH,
  MAX_PANEL_LINKS,
} from '@ahoo-wang/wow-view-engine/spi';
import type { DashboardRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function buildTestEngine() {
  const baseFields = ordersDefinition().fields.map(field =>
    field.name === 'status'
      ? {
          ...field,
          kind: 'enum' as const,
          options: [
            { value: 'NEW', label: 'New' },
            { value: 'PAID', label: 'Paid' },
          ],
        }
      : field,
  );
  const ordersDef = ordersDefinition({
    fields: [
      ...baseFields,
      {
        name: 'secretCode',
        label: 'Secret Code',
        kind: 'string',
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
          aggregatable: false,
        },
      },
      {
        name: 'secretAmount',
        label: 'Secret Amount',
        kind: 'number',
        summary: [AggregationFunction.SUM],
        sensitivity: {
          level: SensitivityLevel.CONFIDENTIAL,
          comparable: false,
          aggregatable: false,
        },
      },
      {
        name: 'createdAt',
        label: 'Created At',
        kind: 'datetime',
        temporal: { type: 'epoch', timeUnit: TimeUnit.MILLISECONDS },
      },
      {
        name: 'closedAt',
        label: 'Closed At',
        kind: 'datetime',
        temporal: { type: 'epoch', timeUnit: TimeUnit.MILLISECONDS },
      },
    ],
    record: {
      rowKey: 'id',
      paging: 'paged',
      layouts: ['table', 'card', 'kanban'],
    },
    analysis: {
      count: true,
      expressions: true,
      dateDiffUnits: [DateDiffUnit.DAY],
      fields: [
        {
          field: 'warehouse',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'amount',
          groups: [],
          functions: [AggregationFunction.SUM, AggregationFunction.AVG],
        },
        {
          field: 'secretAmount',
          groups: [],
          functions: [AggregationFunction.SUM],
        },
        {
          field: 'secretCode',
          groups: [],
          functions: [],
          any: true,
        },
        {
          field: 'createdAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          dateUnits: [AggregationDateUnit.DAY],
          functions: [AggregationFunction.AVG],
        },
        {
          field: 'closedAt',
          groups: [AggregationGroupType.DATE_HISTOGRAM],
          dateUnits: [AggregationDateUnit.DAY],
          functions: [AggregationFunction.AVG],
        },
      ],
    },
    views: [
      {
        id: 'all',
        title: 'All Orders',
        config: recordConfig({
          summaries: [
            { field: 'amount', function: AggregationFunction.SUM },
            { field: 'secretAmount', function: AggregationFunction.SUM },
          ],
          table: {
            columns: [
              { field: 'id' },
              { field: 'warehouse' },
              { field: 'status' },
              { field: 'amount' },
              { field: 'secretAmount' },
              { field: 'secretCode' },
            ],
          },
        }),
      },
      {
        id: 'kanban',
        title: 'Kanban Orders',
        config: recordConfig({
          layout: 'kanban',
          kanban: { lane: 'status' },
          card: { title: 'id', fields: ['warehouse'] },
        }),
      },
      {
        id: 'kpi-amount',
        title: 'Total Revenue',
        config: analysisConfig({
          layout: 'chart',
          groups: [],
          metrics: [
            {
              type: AggregationMetricType.NUMERIC,
              function: AggregationFunction.SUM,
              expression: {
                type: AggregationExpressionType.FIELD,
                field: 'amount',
              },
              alias: 'rev',
            },
          ],
          chart: { type: 'metric', metric: { metric: 'rev', target: 500 } },
        }),
      },
      {
        id: 'kpi-secret',
        title: 'Secret Revenue',
        config: analysisConfig({
          layout: 'chart',
          groups: [],
          metrics: [
            {
              type: AggregationMetricType.NUMERIC,
              function: AggregationFunction.SUM,
              expression: {
                type: AggregationExpressionType.FIELD,
                field: 'secretAmount',
              },
              alias: 'srev',
            },
          ],
          chart: { type: 'metric', metric: { metric: 'srev' } },
        }),
      },
      {
        id: 'gauge-amount',
        title: 'Quota Gauge',
        config: analysisConfig({
          layout: 'chart',
          groups: [],
          metrics: [
            {
              type: AggregationMetricType.NUMERIC,
              function: AggregationFunction.SUM,
              expression: {
                type: AggregationExpressionType.FIELD,
                field: 'amount',
              },
              alias: 'rev',
            },
          ],
          chart: {
            type: 'gauge',
            gauge: { metric: 'rev', target: 500, min: 0, max: 1000 },
          },
        }),
      },
      {
        id: 'funnel-status',
        title: 'Order Funnel',
        config: analysisConfig({
          layout: 'chart',
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'status',
              alias: 'stage',
            },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          chart: {
            type: 'funnel',
            funnel: {
              stages: {
                from: 'group',
                category: 'stage',
                value: 'cnt',
                order: ['NEW', 'PAID'],
              },
            },
          },
        }),
      },
      {
        id: 'pie-wh',
        title: 'By Warehouse Pie',
        config: analysisConfig({
          layout: 'chart',
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'warehouse',
              alias: 'wh',
            },
          ],
          metrics: [{ type: AggregationMetricType.COUNT, alias: 'cnt' }],
          chart: { type: 'pie', pie: { category: 'wh', value: 'cnt' } },
        }),
      },
      {
        id: 'bar-wh',
        title: 'By Warehouse Bar',
        config: analysisConfig({
          layout: 'table',
          groups: [
            {
              type: AggregationGroupType.TERMS,
              field: 'warehouse',
              alias: 'wh',
            },
          ],
          metrics: [
            {
              type: AggregationMetricType.NUMERIC,
              function: AggregationFunction.SUM,
              expression: {
                type: AggregationExpressionType.FIELD,
                field: 'amount',
              },
              alias: 'm0',
            },
            {
              type: AggregationMetricType.NUMERIC,
              function: AggregationFunction.SUM,
              expression: {
                type: AggregationExpressionType.BINARY,
                operator: AggregationExpressionOperator.ADD,
                left: {
                  type: AggregationExpressionType.FIELD,
                  field: 'amount',
                },
                right: {
                  type: AggregationExpressionType.FIELD,
                  field: 'secretAmount',
                },
              },
              alias: 'mSecret',
            },
            {
              type: AggregationMetricType.NUMERIC,
              function: AggregationFunction.AVG,
              expression: {
                type: AggregationExpressionType.DATE_DIFF,
                from: 'createdAt',
                to: 'closedAt',
                unit: DateDiffUnit.DAY,
              },
              alias: 'avgDays',
            },
            {
              type: AggregationMetricType.ANY,
              field: 'secretCode',
              alias: 'anySecret',
            },
          ],
          table: { columns: [], totals: true },
          chart: {
            type: 'bar',
            cartesian: { x: 'wh', series: [{ metric: 'm0' }] },
          },
        }),
      },
    ],
  });

  const boardDef: DashboardDefinition = {
    id: 'crm-board',
    kind: 'dashboard',
    title: 'CRM Overview',
    views: [
      {
        id: 'main',
        title: 'Main',
        config: {
          ...emptyDashboardConfig(),
          timeGrouping: {
            units: [AggregationDateUnit.DAY, AggregationDateUnit.MONTH],
            default: AggregationDateUnit.DAY,
          },
        },
      },
    ],
  };

  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDef,
        source: memorySource([
          {
            id: 'o1',
            warehouse: 'CN',
            status: 'NEW',
            amount: 100,
            secretAmount: 999,
            secretCode: 'TOP-SECRET-1',
            createdAt: 1_700_000_000_000,
            closedAt: 1_700_086_400_000,
          },
          {
            id: 'o2',
            warehouse: 'US',
            status: 'PAID',
            amount: 250,
            secretAmount: 888,
            secretCode: 'TOP-SECRET-2',
            createdAt: 1_700_000_000_000,
            closedAt: 1_700_172_800_000,
          },
        ]),
      },
      { definition: boardDef },
    ],
    store: new MemoryViewStore(),
  });
  return { engine };
}

describe('dashboard_control validation (#9662)', () => {
  it('validates add_panel per kind, update_panel whitelisted content fields, remove_panel, manage_tab, manage_filter, and set_time_grouping', async () => {
    const { engine } = buildTestEngine();
    const dash = (await engine.open(
      'system:crm-board:main',
    )) as DashboardRuntime;
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'dash',
      surfaceRole: 'workbench',
      editable: true,
      engine,
      runtime: dash,
    });
    const tools = createViewEngineTools({
      registry,
      profile: 'analyst',
      allowDashboardDraftEdit: true,
      allowedContentOrigins: ['https://example.com'],
    });
    const control = tools.find(t => t.name === 'dashboard_control')!;
    const inspect = tools.find(t => t.name === 'view_inspect')!;

    // --- 1. add_panel validation per kind ---
    const badPanelSpecs: ToolJsonObject[] = [
      { kind: 'content', content: 'wrong kind' },
      { kind: 'markdown', title: 123 as unknown as string, content: 'x' },
      { kind: 'markdown', title: 'Missing content' },
      { kind: 'heading' },
      { kind: 'heading', content: 'x'.repeat(MAX_HEADING_LENGTH + 1) },
      { kind: 'markdown', content: 'x'.repeat(MAX_MARKDOWN_LENGTH + 1) },
      { kind: 'image' },
      {
        kind: 'image',
        src: 'https://example.com/a.png',
        alt: 1 as unknown as string,
      },
      { kind: 'image', src: 'https://example.com/a.png', fit: 'stretch' },
      {
        kind: 'image',
        src: 'https://example.com/a.png',
        href: 1 as unknown as string,
      },
      { kind: 'links', items: 'not-array' as unknown as ToolJsonObject[] },
      {
        kind: 'links',
        items: Array.from({ length: MAX_PANEL_LINKS + 1 }, (_, i) => ({
          label: `L${i}`,
          href: '/ok',
        })),
      },
      { kind: 'links', items: ['bad' as unknown as ToolJsonObject] },
      { kind: 'links', items: [{ label: '', href: '/ok' }] },
      { kind: 'links', items: [{ label: 'Ok', href: '' }] },
      {
        kind: 'links',
        items: [{ label: 'Ok', href: 123 as unknown as string }],
      },
      {
        kind: 'links',
        items: [
          { label: 'Ok', href: '/ok', description: 42 as unknown as string },
        ],
      },
      { kind: 'view' },
      {
        kind: 'view',
        instanceId: 'system:orders:all',
        owned: { definitionId: 'orders', config: {} },
      },
      {
        kind: 'view',
        instanceId: 'system:orders:all',
        bindings: 'bad' as unknown as ToolJsonObject[],
      },
      {
        kind: 'view',
        instanceId: 'system:orders:all',
        bindings: [{ dashboardField: 'f1' }],
      },
      { kind: 'view', owned: { definitionId: '', config: {} } },
    ];
    for (const panelSpec of badPanelSpecs) {
      const res = (await control.execute(
        { action: 'add_panel', panelSpec },
        callCtx(),
      )) as ToolJsonObject;
      expect(res, JSON.stringify(panelSpec)).toMatchObject({
        ok: false,
        code: 'invalid_arguments',
      });
    }

    // Valid panels of every kind succeed and view_inspect works cleanly after
    const headingRes = (await control.execute(
      {
        action: 'add_panel',
        panelSpec: { kind: 'heading', title: 'Section', content: 'Overview' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(headingRes.ok).toBe(true);
    const headingId = headingRes.panelId as string;

    const imgRes = (await control.execute(
      {
        action: 'add_panel',
        panelSpec: {
          kind: 'image',
          src: 'https://example.com/banner.png',
          alt: 'Banner',
          fit: 'cover',
          href: 'https://example.com/info',
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(imgRes.ok).toBe(true);
    const imgId = imgRes.panelId as string;

    const linksRes = (await control.execute(
      {
        action: 'add_panel',
        panelSpec: {
          kind: 'links',
          items: [{ label: 'Docs', href: '/docs', description: 'Reference' }],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(linksRes.ok).toBe(true);
    const linksId = linksRes.panelId as string;

    const viewRes = (await control.execute(
      {
        action: 'add_panel',
        panelSpec: {
          kind: 'view',
          instanceId: 'system:orders:all',
          bindings: [{ dashboardField: 'region', panelField: 'warehouse' }],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(viewRes.ok).toBe(true);
    const viewPanelId = viewRes.panelId as string;

    const ownedRes = (await control.execute(
      {
        action: 'add_panel',
        panelSpec: {
          kind: 'view',
          owned: {
            definitionId: 'orders',
            config: analysisConfig() as unknown as ToolJsonObject,
          },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(ownedRes.ok).toBe(true);

    const execCtrl = async (args: ToolJsonObject) =>
      (await control.execute(args, callCtx())) as ToolJsonObject;

    // --- 2. update_panel validation & whitelisted content fields ---
    expect(
      (
        await execCtrl({
          action: 'update_panel',
          panelId: 'missing-id',
          panelSpec: { title: 'Nope' },
        })
      ).code,
    ).toBe('not_found');

    expect(
      (
        await execCtrl({
          action: 'update_panel',
          panelId: imgId,
          panelSpec: {},
        })
      ).code,
    ).toBe('invalid_arguments');

    expect(
      (
        await execCtrl({
          action: 'update_panel',
          panelId: imgId,
          panelSpec: { tabId: '' },
        })
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        await execCtrl({
          action: 'update_panel',
          panelId: imgId,
          panelSpec: { tabId: 'nonexistent-tab' },
        })
      ).code,
    ).toBe('not_found');

    for (const badLayout of [
      'bad',
      { x: -1, y: 0, w: 6, h: 2 },
      { x: 20, y: 0, w: 6, h: 2 },
      { x: 0, y: 0, w: 6, h: 2, fixedHeight: 'yes' },
    ]) {
      expect(
        (
          await execCtrl({
            action: 'update_panel',
            panelId: imgId,
            panelSpec: { layout: badLayout as unknown as ToolJsonObject },
          })
        ).code,
      ).toBe('invalid_arguments');
    }

    expect(
      (
        await execCtrl({
          action: 'update_panel',
          panelId: viewPanelId,
          panelSpec: { content: 'nope' },
        })
      ).code,
    ).toBe('unsupported');

    // Incompatible content fields per kind -> invalid_arguments
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: headingId,
            panelSpec: { src: 'https://example.com/a.png' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: headingId,
            panelSpec: { content: 42 as unknown as string },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: headingId,
            panelSpec: { content: 'x'.repeat(MAX_HEADING_LENGTH + 1) },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');

    // Image alt/fit/href/src updates persist cleanly and do NOT inject bogus keys like id
    for (const badImgSpec of [
      { content: 'nope' },
      { src: '' },
      { src: 123 },
      { alt: 123 },
      { fit: 'bad' },
      { href: 123 },
    ]) {
      expect(
        (
          (await control.execute(
            {
              action: 'update_panel',
              panelId: imgId,
              panelSpec: badImgSpec as unknown as ToolJsonObject,
            },
            callCtx(),
          )) as ToolJsonObject
        ).code,
      ).toBe('invalid_arguments');
    }

    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: imgId,
            panelSpec: {
              id: 'hacked-id',
              src: 'https://example.com/v2.png',
              alt: 'Updated Alt',
              fit: 'contain',
              href: 'https://example.com/v2',
              layout: { x: 0, y: 10, w: 8, h: 4, fixedHeight: true },
            },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    const updatedImg = dash
      .getSnapshot()
      .draft.panels.find(p => p.id === imgId) as Extract<
      DashboardPanel,
      { kind: 'image' }
    >;
    expect(updatedImg.id).toBe(imgId);
    expect(updatedImg.alt).toBe('Updated Alt');
    expect(updatedImg.fit).toBe('contain');
    expect(updatedImg.href).toBe('https://example.com/v2');

    // Clearing optional image fields with null
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: imgId,
            panelSpec: { alt: null, fit: null, href: null },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    const clearedImg = dash
      .getSnapshot()
      .draft.panels.find(p => p.id === imgId) as Extract<
      DashboardPanel,
      { kind: 'image' }
    >;
    expect(clearedImg.alt).toBeUndefined();
    expect(clearedImg.fit).toBeUndefined();
    expect(clearedImg.href).toBeUndefined();

    // Links update validation & success
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: linksId,
            panelSpec: { content: 'wrong' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: linksId,
            panelSpec: { items: [{ label: '', href: '/x' }] },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('invalid_arguments');
    expect(
      (
        (await control.execute(
          {
            action: 'update_panel',
            panelId: linksId,
            panelSpec: { items: [{ label: 'New', href: '/new' }] },
          },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);

    // remove_panel on missing panel -> not_found
    expect(
      (
        (await control.execute(
          { action: 'remove_panel', panelId: 'no-such-panel' },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');

    // --- 3. manage_tab & add_panel unknown tabId ---
    const tab1 = (await control.execute(
      { action: 'manage_tab', tabSpec: { op: 'add', title: 'Second' } },
      callCtx(),
    )) as ToolJsonObject;
    expect(tab1.ok).toBe(true);
    const tabId = tab1.tabId as string;

    expect(
      (
        (await control.execute(
          {
            action: 'add_panel',
            tabId: 'missing-tab',
            panelSpec: { kind: 'heading', content: 'Hi' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');
    expect(
      (
        (await control.execute(
          {
            action: 'manage_tab',
            tabSpec: { op: 'rename', tabId: 'missing-tab', title: 'X' },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('not_found');

    // Remove second tab, then attempting to remove the last remaining tab is refused
    expect(
      (
        (await control.execute(
          { action: 'manage_tab', tabSpec: { op: 'remove', tabId } },
          callCtx(),
        )) as ToolJsonObject
      ).ok,
    ).toBe(true);
    const lastTabId = dash.getSnapshot().draft.tabs[0].id;
    expect(
      (
        (await control.execute(
          {
            action: 'manage_tab',
            tabSpec: { op: 'remove', tabId: lastTabId },
          },
          callCtx(),
        )) as ToolJsonObject
      ).code,
    ).toBe('refused');

    // --- 4. manage_filter validation & required/multiple/defaultValue on add ---

    expect(
      (
        await execCtrl({
          action: 'manage_filter',
          filterSpec: { op: 'add', label: 'Bad', type: 'invalid_type' },
        })
      ).code,
    ).toBe('invalid_arguments');

    const addedF = await execCtrl({
      action: 'manage_filter',
      filterSpec: {
        op: 'add',
        label: 'Warehouse',
        type: 'text',
        multiple: true,
        defaultValue: ['CN'],
        required: true,
      },
    });
    expect(addedF.ok).toBe(true);
    const fName = addedF.filterName as string;
    const fDef = dash.getSnapshot().draft.fields.find(f => f.name === fName)!;
    expect(fDef.multiple).toBe(true);
    expect(fDef.required).toBe(true);
    expect(fDef.default).toEqual(['CN']);

    expect(
      (
        await execCtrl({
          action: 'manage_filter',
          filterSpec: { op: 'rename', name: 'missing-filter', label: 'X' },
        })
      ).code,
    ).toBe('not_found');
    expect(
      (
        await execCtrl({
          action: 'manage_filter',
          filterSpec: {
            op: 'bind',
            name: fName,
            panelId: 'missing-panel',
            panelField: 'warehouse',
          },
        })
      ).code,
    ).toBe('not_found');
    expect(
      (
        await execCtrl({
          action: 'manage_filter',
          filterSpec: {
            op: 'bind',
            name: fName,
            panelId: headingId,
            panelField: 'warehouse',
          },
        })
      ).code,
    ).toBe('unsupported');
    expect(
      (
        await execCtrl({
          action: 'manage_filter',
          filterSpec: { op: 'unbind', name: fName, panelId: 'missing-panel' },
        })
      ).code,
    ).toBe('not_found');

    // --- 5. set_time_grouping: null reset, invalid unit, host lock ---
    expect(
      (
        await execCtrl({
          action: 'set_time_grouping',
          timeUnit: AggregationDateUnit.MONTH,
        })
      ).currentUnit,
    ).toBe(AggregationDateUnit.MONTH);
    expect(
      (await execCtrl({ action: 'set_time_grouping', timeUnit: null }))
        .currentUnit,
    ).toBe(AggregationDateUnit.DAY);
    expect(
      (
        await execCtrl({
          action: 'set_time_grouping',
          timeUnit: AggregationDateUnit.YEAR,
        })
      ).code,
    ).toBe('validation_failed');

    // Hold filter + unit and verify lockedByHost in view_inspect!
    dash.holdFilters({
      values: { [fName]: ['CN'] },
      unit: AggregationDateUnit.MONTH,
    });
    expect(
      (
        await execCtrl({
          action: 'set_time_grouping',
          timeUnit: AggregationDateUnit.DAY,
        })
      ).code,
    ).toBe('forbidden');

    const inspected = (await inspect.execute({}, callCtx())) as ToolJsonObject;
    expect(inspected.ok).toBe(true);
    expect(inspected.timeGrouping).toMatchObject({
      currentUnit: AggregationDateUnit.MONTH,
      lockedByHost: true,
    });
    const fInspected = (inspected.filters as ToolJsonObject[]).find(
      f => f.name === fName,
    );
    expect(fInspected?.lockedByHost).toBe(true);

    engine.dispose();
  });
});

describe('dashboard view_inspect batch panel summaries, editability, malformed guard, and budget shrinking', () => {
  it('surfaces editable, allowedDraftActions, and compact redacted dataSummary for all loaded panels in one call', async () => {
    const { engine } = buildTestEngine();
    expect(engine.definitionIssues('orders')).toEqual([]);
    const dash = (await engine.open(
      'system:crm-board:main',
    )) as DashboardRuntime;
    await Promise.all([
      dash.preload('system:orders:all'),
      dash.preload('system:orders:kanban'),
      dash.preload('system:orders:kpi-amount'),
      dash.preload('system:orders:kpi-secret'),
      dash.preload('system:orders:gauge-amount'),
      dash.preload('system:orders:funnel-status'),
      dash.preload('system:orders:pie-wh'),
      dash.preload('system:orders:bar-wh'),
    ]);
    dash.setBuilding(true);
    const pRecord = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:all',
      title: 'Orders Table',
    })!;
    const pKanban = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:kanban',
      title: 'Orders Kanban',
    })!;
    const pKpi = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:kpi-amount',
      title: 'Revenue KPI',
    })!;
    const pSecretKpi = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:kpi-secret',
      title: 'Secret KPI',
    })!;
    const pGauge = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:gauge-amount',
      title: 'Quota Gauge',
    })!;
    const pFunnel = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:funnel-status',
      title: 'Order Funnel',
    })!;
    const pPie = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:pie-wh',
      title: 'Warehouse Pie',
    })!;
    const pBar = dash.addPanel({
      kind: 'view',
      instanceId: 'system:orders:bar-wh',
      title: 'Warehouse Bar',
    })!;
    dash.addPanel({ kind: 'heading', content: 'Summary Section' });
    dash.setBuilding(false);

    // Wait for all panel runtimes to resolve and execute their memorySource queries
    await dash.ready();
    dash.apply();
    dash.refresh();
    await new Promise(resolve => setTimeout(resolve, 60));

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'wb-dash',
      surfaceRole: 'workbench',
      editable: true,
      engine,
      runtime: dash,
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'ro-dash',
      surfaceRole: 'embed',
      editable: false,
      engine,
      runtime: dash,
    });

    const analystTools = createViewEngineTools({
      registry,
      profile: 'analyst',
    });
    const operatorTools = createViewEngineTools({
      registry,
      profile: 'operator',
    });
    const analystInspect = analystTools.find(t => t.name === 'view_inspect')!;
    const operatorInspect = operatorTools.find(t => t.name === 'view_inspect')!;

    // 1. Analyst on workbench dashboard: editable=true + allowedDraftActions populated
    const wbOut = (await analystInspect.execute(
      { targetId: 'wb-dash' },
      callCtx(),
    )) as ToolJsonObject;
    expect(wbOut.editable).toBe(true);
    expect(wbOut.allowedDraftActions as string[]).toContain('add_panel');

    const panels = wbOut.panels as ToolJsonObject[];
    const byId = new Map(panels.map(p => [p.id as string, p]));

    // Record table panel summary (redacts confidential secretCode & secretAmount summary!)
    const pRecPanel = byId.get(pRecord);
    const recSummary = pRecPanel?.dataSummary as ToolJsonObject;
    expect(
      recSummary,
      JSON.stringify(
        dash.getSnapshot().panels.map(p => ({
          id: p.id,
          issues: p.issues,
          hasRt: Boolean(p.runtime),
        })),
      ),
    ).toMatchObject({
      kind: 'record',
      total: 2,
      pageRowCount: 2,
    });
    const summariesObj = recSummary.summaries as Record<string, ToolJsonObject>;
    expect(summariesObj).toEqual({
      amount: {
        function: AggregationFunction.SUM,
        value: 350,
        scope: 'total',
      },
      secretAmount: {
        function: AggregationFunction.SUM,
        value: REDACTED_VALUE,
        scope: 'total',
      },
    });
    const sampleRows = recSummary.sampleRows as ToolJsonObject[];
    expect(sampleRows).toHaveLength(2);
    expect(sampleRows[0].secretCode).toBe(REDACTED_VALUE);

    // Kanban record panel summary includes lanes
    const kanbanSummary = byId.get(pKanban)?.dataSummary as ToolJsonObject;
    expect(kanbanSummary.kind).toBe('record');
    expect((kanbanSummary.lanes as ToolJsonObject[]).length).toBeGreaterThan(0);

    // Metric KPI panel summary (normal + confidential redacted)
    expect(byId.get(pKpi)?.dataSummary).toMatchObject({
      kind: 'analysis',
      chartType: 'metric',
      headline: 350,
    });
    // A chart over a sensitive field shows none of its figures.
    expect(byId.get(pSecretKpi)?.dataSummary).toMatchObject({
      kind: 'analysis',
      chartType: 'metric',
      withheld: expect.stringContaining('sensitive field'),
    });
    expect(byId.get(pSecretKpi)?.dataSummary).not.toHaveProperty('headline');

    // Gauge, Funnel, Pie, Bar/Table summaries
    expect(byId.get(pGauge)?.dataSummary).toMatchObject({
      kind: 'analysis',
      chartType: 'gauge',
      value: 350,
      target: 500,
    });
    expect(byId.get(pFunnel)?.dataSummary).toMatchObject({
      kind: 'analysis',
      chartType: 'funnel',
    });
    expect(
      ((byId.get(pFunnel)?.dataSummary as ToolJsonObject).stages as unknown[])
        .length,
    ).toBeGreaterThan(0);
    expect(byId.get(pPie)?.dataSummary).toMatchObject({
      kind: 'analysis',
      chartType: 'pie',
      total: 2,
    });

    const barSummary = byId.get(pBar)?.dataSummary as ToolJsonObject;
    expect(barSummary).toMatchObject({
      kind: 'analysis',
      chartType: 'bar',
      rowCount: 2,
    });
    const barRows = barSummary.topRows as ToolJsonObject[];
    expect(barRows[0].mSecret).toBe(REDACTED_VALUE);
    expect(barRows[0].anySecret).toBe(REDACTED_VALUE);
    expect((barSummary.totals as ToolJsonObject).mSecret).toBe(REDACTED_VALUE);

    // 2. Embedded dashboard (editable: false) & operator profile (allowDraftEdit: false) both surface editable=false & empty allowedDraftActions
    const roOut = (await analystInspect.execute(
      { targetId: 'ro-dash' },
      callCtx(),
    )) as ToolJsonObject;
    expect(roOut.editable).toBe(false);
    expect(roOut.allowedDraftActions).toEqual([]);

    const opOut = (await operatorInspect.execute(
      { targetId: 'wb-dash' },
      callCtx(),
    )) as ToolJsonObject;
    expect(opOut.editable).toBe(false);
    expect(opOut.allowedDraftActions).toEqual([]);

    // 3. Budget shrink steps trim the lists of a dataSummary first, then the dataSummary under tight byte limits
    const tightTools = createViewEngineTools({
      registry,
      profile: 'analyst',
      maxOutputBytes: 3200,
    });
    const tightInspect = tightTools.find(t => t.name === 'view_inspect')!;
    const tightOut = (await tightInspect.execute(
      { targetId: 'wb-dash' },
      callCtx(),
    )) as ToolJsonObject;
    expect(tightOut.ok).toBe(true);
    expect(tightOut.outputTruncated).toBe(true);

    const veryTightTools = createViewEngineTools({
      registry,
      profile: 'analyst',
      maxOutputBytes: 1800,
    });
    const veryTightInspect = veryTightTools.find(
      t => t.name === 'view_inspect',
    )!;
    const veryTightOut = (await veryTightInspect.execute(
      { targetId: 'wb-dash' },
      callCtx(),
    )) as ToolJsonObject;
    expect(veryTightOut.ok).toBe(true);
    expect(veryTightOut.outputTruncated).toBe(true);

    engine.dispose();
  });

  it('guards view_inspect against malformed stored content panels without throwing TypeError', async () => {
    const boardDef: DashboardDefinition = {
      id: 'corrupt-board',
      kind: 'dashboard',
      title: 'Corrupt Board',
      views: [
        {
          id: 'main',
          title: 'Main',
          config: {
            ...emptyDashboardConfig(),
            panels: [
              {
                id: 'bad-md',
                kind: 'markdown',
                layout: { x: 0, y: 0, w: 6, h: 2 },
              } as unknown as DashboardPanel,
              {
                id: 'bad-img',
                kind: 'image',
                layout: { x: 6, y: 0, w: 6, h: 2 },
              } as unknown as DashboardPanel,
              {
                id: 'bad-links',
                kind: 'links',
                layout: { x: 12, y: 0, w: 6, h: 2 },
              } as unknown as DashboardPanel,
              {
                id: 'bad-unknown',
                kind: 'mystery',
                layout: { x: 18, y: 0, w: 6, h: 2 },
              } as unknown as DashboardPanel,
            ],
          },
        },
      ],
    };

    const engine = new ViewEngine({
      resources: [{ definition: boardDef }],
      store: new MemoryViewStore(),
    });
    const dash = (await engine.open(
      'system:corrupt-board:main',
    )) as DashboardRuntime;
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'corrupt',
      surfaceRole: 'workbench',
      engine,
      runtime: dash,
    });
    const inspect = createViewEngineTools({ registry }).find(
      t => t.name === 'view_inspect',
    )!;
    const out = (await inspect.execute({}, callCtx())) as ToolJsonObject;
    expect(out.ok).toBe(true);
    const panels = out.panels as ToolJsonObject[];
    expect(panels.find(p => p.id === 'bad-md')?.contentPreview).toBe('');
    expect(panels.find(p => p.id === 'bad-img')?.contentPreview).toBe('');
    expect(panels.find(p => p.id === 'bad-links')?.contentPreview).toBe(
      '0 links',
    );
    expect(panels.find(p => p.id === 'bad-unknown')?.contentPreview).toBe('');

    engine.dispose();
  });
});
