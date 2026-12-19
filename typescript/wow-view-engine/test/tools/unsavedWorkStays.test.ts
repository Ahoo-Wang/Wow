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
 * No tool discards the user's unsaved work on the model's word: a draft
 * that differs from its saved view, a form field the user edited. The tool
 * refuses and the model asks the user to save or discard in the interface.
 */

import { describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolJsonObject,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';
import { MemoryViewStore, ViewEngine } from '../../src/index.js';
import type { RecordViewRuntime } from '../../src/runtime/index.js';
import { memorySource } from '../../src/testing/index.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type ViewToolRegistry,
  type WorkbenchSwitchResult,
} from '../../src/tools/index.js';
import { UNSAVED_WORK_HINT } from '../../src/tools/unsavedWork.js';
import { ordersDefinition } from '../fixtures.js';

function ctx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

async function recordSurface() {
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition(),
        source: memorySource([
          { id: 'o1', status: 'NEW', amount: 10 },
          { id: 'o2', status: 'PAID', amount: 20 },
        ]),
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:all')) as RecordViewRuntime;
  // A switch that discards the draft when, and only when, it is told to.
  const switchView = vi.fn(
    (
      instanceId: string,
      options?: { readonly forceDiscardDirty?: boolean },
    ): Promise<WorkbenchSwitchResult> => {
      if (runtime.getSnapshot().dirty && options?.forceDiscardDirty !== true) {
        return Promise.resolve({
          ok: false,
          blockedBy: 'dirty',
          message: 'Current view has unsaved changes.',
        });
      }
      runtime.revert();
      return Promise.resolve({ ok: true, instanceId, title: instanceId });
    },
  );
  const registry: ViewToolRegistry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'record',
    targetId: 'orders',
    surfaceRole: 'workbench',
    engine,
    runtime,
    switchView,
  });
  const tools = createViewEngineTools({ registry, profile: 'full' });
  const tool = (name: string): WowTool => tools.find(t => t.name === name)!;
  const run = async (name: string, args: ToolJsonObject) =>
    (await tool(name).execute(args, ctx())) as ToolJsonObject;
  // The user's unsaved edit: a page size chosen in the view.
  const edit = () => {
    runtime.edit({ pageSize: 7 });
    expect(runtime.getSnapshot().dirty).toBe(true);
  };
  return { engine, runtime, registry, switchView, tool, run, edit };
}

describe('view_query keeps the user’s unsaved draft', () => {
  it.each([
    ['reset', { reset: true }],
    ['reset with a refresh', { reset: true, refresh: true }],
  ])('refuses a %s while the draft has unsaved changes', async (_n, args) => {
    const { runtime, run, edit } = await recordSurface();
    edit();
    const out = await run('view_query', { targetId: 'orders', ...args });
    expect(out.ok).toBe(false);
    expect(out.code).toBe('blocked_dirty');
    expect(out.hint).toBe(UNSAVED_WORK_HINT);
    expect(runtime.getSnapshot().dirty).toBe(true);
    expect(runtime.getSnapshot().draft.pageSize).toBe(7);
  });

  it('still resets a draft that has nothing unsaved', async () => {
    const { run } = await recordSurface();
    const out = await run('view_query', { targetId: 'orders', reset: true });
    expect(out.ok).toBe(true);
  });

  it.each([
    ['without a discard argument', {}],
    ['with forceDiscardDirty: true', { forceDiscardDirty: true }],
  ])('switches no view over unsaved changes %s', async (_n, extra) => {
    const { runtime, run, edit, switchView } = await recordSurface();
    edit();
    const out = await run('view_query', {
      targetId: 'orders',
      presetId: 'system:orders:by-status',
      ...extra,
    });
    expect(out.code).toBe('blocked_dirty');
    expect(out.hint).toBe(UNSAVED_WORK_HINT);
    expect(switchView).toHaveBeenCalledWith('system:orders:by-status');
    expect(runtime.getSnapshot().draft.pageSize).toBe(7);
  });

  it('offers no argument that discards unsaved changes', async () => {
    const { tool } = await recordSurface();
    expect(JSON.stringify(tool('view_query').parameters)).not.toMatch(
      /discard unsaved|forceDiscard/i,
    );
  });
});
