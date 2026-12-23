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
 * A dataset of a service that gave the host's list of datasets none (#10374)
 * is no definition of the engine: the page's tools name the service beside
 * every list a dataset would be in, and do not say that it was not found. A
 * host whose list cannot be read at all takes away the list of datasets alone.
 */

import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import {
  type AnalysisViewRuntime,
  MemoryViewStore,
  ViewEngine,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import type { ViewToolRegistry } from '../../src/view/types.js';
import { analysisConfig, ordersDefinition } from '../fixtures.js';

const MISSING = 'shop.orders';
const NOTE =
  '"ordering", "billing" gave no listing: datasets of theirs may exist that are not in this list.';

let engine: ViewEngine;
let registry: ViewToolRegistry;

function hostMisses(missing: readonly string[] | undefined) {
  registry.setHostContext({
    listDatasets: () =>
      Promise.resolve({
        datasets: [{ id: 'orders', title: 'Orders' }],
        ...(missing ? { missing } : {}),
      }),
  });
}

/** A host of its own list, which reads a directory that answers 503. */
function hostCannotList() {
  registry.setHostContext({
    listDatasets: () => Promise.reject(new Error('503 wow.peer.unavailable')),
  });
}

async function run(
  name: string,
  args: ToolJsonObject,
): Promise<ToolJsonObject> {
  const tool = createViewEngineTools({
    registry,
    viewManagePolicy: { enabled: true },
  }).find(each => each.name === name)!;
  return (await tool.execute(args, {
    signal: new AbortController().signal,
    confirmedAt: 1,
  })) as ToolJsonObject;
}

beforeEach(async () => {
  engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition({
          views: [
            { id: 'byWarehouse', title: 'Analysis', config: analysisConfig() },
          ],
        }),
        source: memorySource([]),
      },
    ],
    store: new MemoryViewStore(),
  });
  registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  registry.registerSurface({
    kind: 'analysis',
    targetId: 'orders',
    surfaceRole: 'workbench',
    engine,
    runtime: (await engine.open(
      'system:orders:byWarehouse',
    )) as AnalysisViewRuntime,
  });
});
afterEach(() => engine.dispose());

describe('a list of the catalog while a service gave no listing', () => {
  it.each([
    ['all', [NOTE]],
    ['definitions', [NOTE]],
    ['datasets', [NOTE]],
    ['views', [NOTE]],
    // No dataset is a dashboard.
    ['dashboards', undefined],
  ])(
    'of scope %s warns %j, whatever the filter leaves',
    async (scope, warnings) => {
      const list = () =>
        run('catalog_discover', { action: 'list', scope, keyword: 'invoices' });
      hostMisses(['ordering', 'billing']);
      expect((await list()).warnings).toEqual(warnings);
      hostMisses(undefined);
      expect(await list()).not.toHaveProperty('warnings');
    },
  );
});

describe("a list of the catalog while the host's list of datasets cannot be read", () => {
  it.each([
    ['definitions', { definitions: [{ id: 'orders' }] }],
    ['views', { views: [{ id: 'system:orders:byWarehouse' }] }],
  ])(
    'of scope %s says so beside what the engine holds',
    async (scope, held) => {
      hostCannotList();
      expect(
        await run('catalog_discover', { action: 'list', scope }),
      ).toMatchObject({
        ok: true,
        ...held,
        warnings: [
          'The list of datasets could not be read: some may exist that are not in this list.',
        ],
      });
    },
  );

  it.each(['all', 'datasets'])(
    'of scope %s, which lists them, fails',
    async scope => {
      hostCannotList();
      expect(
        await run('catalog_discover', { action: 'list', scope }),
      ).toMatchObject({ ok: false, code: 'failed' });
    },
  );
});

describe('a definition the engine does not hold while a service gave no listing', () => {
  it.each<[string, string, (id: string) => ToolJsonObject]>([
    [
      'view_schema',
      'catalog_discover',
      definitionId => ({ action: 'view_schema', definitionId }),
    ],
    [
      'open_ad_hoc',
      'view_explore',
      targetDefinitionId => ({
        action: 'open_ad_hoc',
        targetDefinitionId,
        adHoc: { kind: 'record', config: {}, showInWorkbench: false },
      }),
    ],
    [
      'cross_dataset_drill',
      'view_explore',
      targetDefinitionId => ({
        action: 'cross_dataset_drill',
        targetDefinitionId,
        row: { warehouse: 'CN' },
      }),
    ],
    [
      'field_lookup_values',
      'field_lookup_values',
      definitionId => ({ source: 'definition', definitionId, field: 'status' }),
    ],
    [
      'set_default',
      'view_manage',
      definitionId => ({ action: 'set_default', definitionId }),
    ],
  ])('%s says that it may be one of theirs', async (_what, tool, argsOf) => {
    hostMisses(['ordering', 'billing']);
    const refused = await run(tool, argsOf(MISSING));
    expect(refused).toMatchObject({
      ok: false,
      code: 'failed',
      message: `No definition "${MISSING}" is registered, but "ordering", "billing" gave no listing: it may be a dataset of theirs.`,
      hint: 'Do not say that the dataset does not exist. Try again later, or use one that is listed.',
    });
    expect(JSON.stringify(refused)).not.toMatch(/not.found/i);

    hostCannotList();
    expect(await run(tool, argsOf(MISSING))).toMatchObject({
      ok: false,
      code: 'failed',
      message: `No definition "${MISSING}" is registered, but the list of datasets could not be read: it may be a dataset.`,
      hint: refused.hint,
    });

    hostMisses(undefined);
    expect(await run(tool, argsOf(MISSING))).toMatchObject({
      ok: false,
      code: 'not_found',
    });
  });

  it('is still told of as the view it is, when it is the id of one', async () => {
    hostMisses(['ordering', 'billing']);
    expect(
      await run('catalog_discover', {
        action: 'view_schema',
        definitionId: 'system:orders:byWarehouse',
      }),
    ).toMatchObject({ code: 'not_found', suggestedDefinitionId: 'orders' });
  });
});
