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

/** The engine, the saved views and the `view_manage` tool the manage suites share. */
import type {
  ToolCallContext,
  ToolConfirmationPrompt,
} from '../../src/core/contract.js';
import { vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  ViewStoreError,
  emptyDashboardConfig,
  type ViewInstance,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { createViewToolRegistry } from '../../src/view/index.js';
import { createViewManageTool } from '../../src/view/manageView.js';
import { analysisConfig, ordersDefinition } from '../fixtures.js';

/** A store whose next create, save, rename, change of audience, delete or preference write is lost on the way (`UNAVAILABLE`). */
export class FlakyStore extends MemoryViewStore {
  loseNextCreate = false;
  loseNextSave = false;

  override save(
    ...args: Parameters<MemoryViewStore['save']>
  ): Promise<ViewInstance> {
    if (this.loseNextSave) {
      this.loseNextSave = false;
      return Promise.reject(new ViewStoreError('UNAVAILABLE', 'lost'));
    }
    return super.save(...args);
  }
  loseNextChangeAudience = false;
  loseNextPreferences = false;

  override changeAudience(
    ...args: Parameters<MemoryViewStore['changeAudience']>
  ): Promise<ViewInstance> {
    if (this.loseNextChangeAudience) {
      this.loseNextChangeAudience = false;
      return Promise.reject(new ViewStoreError('UNAVAILABLE', 'lost'));
    }
    return super.changeAudience(...args);
  }

  override setPreferences(
    ...args: Parameters<MemoryViewStore['setPreferences']>
  ): ReturnType<MemoryViewStore['setPreferences']> {
    if (this.loseNextPreferences) {
      this.loseNextPreferences = false;
      return Promise.reject(new ViewStoreError('UNAVAILABLE', 'lost'));
    }
    return super.setPreferences(...args);
  }
  loseNextRename = false;
  loseNextDelete = false;

  override create(
    ...args: Parameters<MemoryViewStore['create']>
  ): Promise<ViewInstance> {
    if (this.loseNextCreate) {
      this.loseNextCreate = false;
      return Promise.reject(new ViewStoreError('UNAVAILABLE', 'lost'));
    }
    return super.create(...args);
  }

  override delete(
    ...args: Parameters<MemoryViewStore['delete']>
  ): Promise<void> {
    if (this.loseNextDelete) {
      this.loseNextDelete = false;
      return Promise.reject(new ViewStoreError('UNAVAILABLE', 'lost'));
    }
    return super.delete(...args);
  }

  override rename(
    ...args: Parameters<MemoryViewStore['rename']>
  ): Promise<ViewInstance> {
    if (this.loseNextRename) {
      this.loseNextRename = false;
      return Promise.reject(new ViewStoreError('UNAVAILABLE', 'lost'));
    }
    return super.rename(...args);
  }
}

export const POLICY = {
  enabled: true,
  allowSavePersonal: true,
  allowSaveShared: true,
  allowPublishSystem: true,
  allowDelete: true,
} as const;

export function ctx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return { signal: new AbortController().signal, ...extra };
}

export async function fixture() {
  // Every permission granted: a row meets the tool's rule, not the store's.
  const store = new FlakyStore({
    permissions: () => ({
      createPersonal: true,
      createShared: true,
      editSystem: true,
      setDefault: true,
      reorder: true,
      instance: () => ({
        save: true,
        rename: true,
        delete: true,
        changeAudience: true,
      }),
    }),
  });
  const engine = new ViewEngine({
    resources: [
      {
        definition: ordersDefinition(),
        source: memorySource([{ id: 'o1', status: 'NEW', amount: 1 }]),
      },
      {
        definition: {
          id: 'dash',
          title: 'Board',
          kind: 'dashboard',
          views: [
            { id: 'main', title: 'Main Board', config: emptyDashboardConfig() },
          ],
        },
      },
    ],
    store,
  });
  const base = await engine.open('system:orders:all');
  const team = await engine.saveAs(base, {
    title: 'Team view',
    scope: 'shared',
  });
  const mine = await engine.saveAs(base, {
    title: 'My scratch copy',
    scope: 'personal',
  });
  const boardBase = await engine.open('system:dash:main');
  const board = await engine.saveAs(boardBase, {
    title: 'Sales board',
    scope: 'personal',
  });
  // The surface on screen shows a third view, which the calls below do not name.
  const onScreen = await engine.open(mine.id);
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  const leaveScreen = registry.registerSurface({
    kind: 'record',
    targetId: 'screen',
    surfaceRole: 'workbench',
    engine,
    runtime: onScreen as Extract<typeof onScreen, { kind: 'record' }>,
  });
  let clock = 1_000;
  const manage = createViewManageTool({
    registry,
    policy: POLICY,
    now: () => clock,
  });
  const tick = () => (clock += 1);
  /** Puts the saved board on screen as surface `B`, with one view panel. */
  const boardOnScreen = async () => {
    const runtime = await engine.open(board.id);
    if (runtime.kind !== 'dashboard') throw new Error('expected a board');
    runtime.setBuilding(true);
    const panelId = runtime.addPanel({
      kind: 'view',
      instanceId: team.id,
      title: 'Team panel',
    });
    const ownedId = runtime.addPanel({
      kind: 'view',
      title: 'Owned chart',
      owned: { definitionId: 'orders', config: analysisConfig() },
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'B',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    // The panel's own view is read as the board draws it.
    await vi.waitFor(() => {
      if (runtime.panelRuntime(panelId!)?.getSnapshot().saved == null)
        throw new Error('panel view not read yet');
    });
    return { panelId: panelId!, ownedId: ownedId!, runtime };
  };
  return {
    /** A row's own note: the owned panel's id once the board is on screen. */
    ownedId: '',
    store,
    engine,
    registry,
    manage,
    team,
    mine,
    board,
    tick,
    leaveScreen,
    boardOnScreen,
  };
}

export function line(prompt: ToolConfirmationPrompt, label: string) {
  return prompt.lines.find(found => found.label === label)?.value;
}

export type Fixture = Awaited<ReturnType<typeof fixture>>;
