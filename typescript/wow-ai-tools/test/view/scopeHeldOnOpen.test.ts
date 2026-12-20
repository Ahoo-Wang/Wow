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

/** A view held by a scope its definition refuses, under the assistant's tools. */

import { describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type FilterTree,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

const unknownField = {
  op: 'and',
  children: [{ field: 'nope', operator: 'eq', value: 'x' }],
} as unknown as FilterTree;

describe('a view opened on a scope its definition refuses', () => {
  it('runs nothing the assistant opens from it, and asks nothing', async () => {
    const source = memorySource([{ id: '1', warehouse: 'CN' }]);
    const paged = vi.spyOn(source, 'paged');
    const engine = new ViewEngine({
      resources: [{ definition: ordersDefinition(), source }],
      store: new MemoryViewStore(),
    });
    const runtime = engine.create('orders', {
      title: 'Mine',
      audience: 'personal',
      config: recordConfig(),
      scopeFilter: unknownField,
    });
    runtime.apply();
    expect(runtime.getSnapshot().query.error?.code).toBe(
      'runtime.scope.refused',
    );
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'it',
      surfaceRole: 'workbench',
      engine,
      runtime,
    } as never);
    const tools = createViewEngineTools({ registry });
    const call = (name: string, args: object) =>
      tools
        .find(tool => tool.name === name)!
        .execute(args as never, { signal: new AbortController().signal });
    expect(
      await call('view_explore', {
        action: 'open_ad_hoc',
        adHoc: { kind: 'record', config: {}, showInWorkbench: false },
      }),
    ).toMatchObject({ ok: false, code: 'forbidden' });
    const asked = (await call('view_query', { sort: [] })) as {
      warnings: string[];
    };
    expect(asked.warnings).toEqual([expect.stringContaining('Do not retry')]);
    expect(paged).not.toHaveBeenCalled();
  });
});
