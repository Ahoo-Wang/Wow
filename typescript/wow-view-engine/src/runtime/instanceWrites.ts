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

import { addPanel } from '../dashboard/index.js';
import {
  audienceOf,
  type DashboardViewConfig,
  type ViewAudience,
  type ViewDefinition,
  parseSystemInstanceId,
  toSummary,
  ViewStoreError,
  type ViewInstance,
  type ViewInstanceSummary,
  type ViewScope,
} from '../model/index.js';
import { issue } from '../filter/index.js';
import type {
  InstancePermissions,
  ReadOptions,
  ViewStore,
} from '../store/ViewStore.js';
import { requireReadable, requireTitle } from './commandChecks.js';
import { readFor } from './lifetime.js';
import type { PermissionGuard } from './permissions.js';
import type { ManagedViewRuntime } from './viewRuntimeTypes.js';
import { ViewCommandError, type WritePayload } from './write.js';
import type { WriteLedger } from './writeLedger.js';

/** What a write addressed by id reaches back into the engine for. */
export interface InstanceWritesHost {
  store: ViewStore;
  guard: PermissionGuard;
  definition(id: string): ViewDefinition;
  /** Drops the open views disposed without being closed. */
  prune(): void;
  /** Every open view of the instance. */
  holders(id: string): ManagedViewRuntime[];
  /** The instance as the last list read it. */
  listed(id: string): ViewInstanceSummary | undefined;
  /** One view whole, code-declared or stored (`ViewOpening.readInstance`). */
  readInstance(id: string): Promise<ViewInstance>;
  /** The views a definition declares in code; none for one not registered. */
  declared(definitionId: string): ViewInstance[];
  maxDashboardPanels: number;
  ledger: WriteLedger;
}

/**
 * The writes the engine addresses to a saved view by its id — rename,
 * 设为共享／设为个人, delete, and 放进仪表盘 — each asked before it is sent,
 * then one dispatch through the ledger. Held apart from `ViewEngine`, which
 * documents each one and hands it on.
 */
export class InstanceWrites {
  constructor(private readonly host: InstanceWritesHost) {}

  async rename(id: string, title: string): Promise<ViewInstance> {
    const dispatch = this.host.ledger.begin();
    title = requireTitle(title);
    const { revision, runtime } = await this.locate(
      id,
      'rename',
      dispatch.stillCalling,
    );
    const payload: WritePayload = { action: 'rename', id, revision, title };
    return (await dispatch(payload, runtime)) as ViewInstance;
  }

  async changeAudience(
    id: string,
    audience: ViewAudience,
  ): Promise<ViewInstance> {
    const { store, ledger } = this.host;
    const dispatch = ledger.begin();
    if (!store.changeAudience)
      throw new ViewCommandError(issue('view.changeAudience.unsupported', []));
    const { revision, scope, runtime } = await this.locate(
      id,
      'changeAudience',
      dispatch.stillCalling,
    );
    if (audienceOf(scope) === audience)
      return (
        runtime?.getSnapshot().saved ??
        (await readFor(dispatch.stillCalling, store.get(id)))
      );
    const payload: WritePayload = {
      action: 'changeAudience',
      id,
      revision,
      audience,
    };
    return (await dispatch(payload, runtime)) as ViewInstance;
  }

  async delete(id: string): Promise<void> {
    const dispatch = this.host.ledger.begin();
    const { definitionId, revision, runtime } = await this.locate(
      id,
      'delete',
      dispatch.stillCalling,
    );
    const payload: WritePayload = {
      action: 'delete',
      id,
      definitionId,
      revision,
    };
    await dispatch(payload, runtime);
  }

  /**
   * The saved view `instanceId` as one more panel on the board `boardId`,
   * written as the board's save in place (see `ViewEngine.addToDashboard`).
   */
  async addToDashboard(
    boardId: string,
    instanceId: string,
  ): Promise<ViewInstance> {
    const { store, ledger, maxDashboardPanels: max } = this.host;
    const dispatch = ledger.begin();
    const { revision, definitionId, scope, runtime } = await this.locate(
      boardId,
      'save',
      dispatch.stillCalling,
    );
    if (this.host.definition(definitionId).kind !== 'dashboard')
      throw new ViewCommandError(issue('view.addToDashboard.not-board', []));
    // Edits not yet saved on an open board: a save under them would take
    // them, or leave them over a baseline they were not made on.
    const holders = this.host.holders(boardId);
    if (holders.some(holder => holder.getSnapshot().dirty))
      throw new ViewCommandError(issue('view.addToDashboard.unsaved', []));
    const board =
      runtime?.getSnapshot().saved ??
      (await readFor(dispatch.stillCalling, store.get(boardId)));
    // The board is a stored one (`locate`); what goes on it may be declared
    // in code, which no store holds.
    const view = await readFor(
      dispatch.stillCalling,
      this.host.readInstance(instanceId),
    );
    // A board saved and not opened, or opened and refused by its admission,
    // is read as it was stored (#7897).
    const added = addPanel(
      requireReadable(board.config, true) as DashboardViewConfig,
      { kind: 'view', instanceId },
      { view: view.config, max },
    );
    if (!added)
      throw new ViewCommandError(
        issue('view.addToDashboard.full', [], { max }),
      );
    // What an open board takes from the board saved is the ledger's to do
    // (`applyWriteEffect`), so a retry does it too: as it now is, or the
    // panel carried onto edits its reader made while this was out.
    return (await dispatch(
      {
        action: 'save',
        id: boardId,
        revision,
        config: added.config,
        addedPanel: added.id,
      },
      undefined,
      // The board's own scope: the save goes out through no runtime, and a
      // system board's rule is asked of it like any other (#8071).
      { scope },
    )) as ViewInstance;
  }

  /**
   * The instance `id` as a write by id reads it (`ViewEngine.instance`): an
   * open view's baseline, else the last list, else the store; a
   * code-declared one as its definition declares it.
   */
  async read(
    id: string,
    options: ReadOptions = {},
  ): Promise<ViewInstanceSummary> {
    const declared = parseSystemInstanceId(id);
    if (declared) {
      const view = this.host
        .declared(declared.definitionId)
        .find(found => found.id === id);
      if (!view) throw new ViewStoreError('NOT_FOUND', `No such view: ${id}`);
      return toSummary(view);
    }
    const { summary } = await this.found(id, options);
    // One view's summary is answered without its config, whatever the
    // listing held of it.
    if (!('kind' in summary)) return toSummary(summary);
    const {
      id: at,
      definitionId,
      title,
      scope,
      kind,
      revision,
      stored,
    } = summary;
    return {
      id: at,
      definitionId,
      title,
      scope,
      kind,
      revision,
      ...(stored ? { stored } : {}),
    };
  }

  private async found(
    id: string,
    options: ReadOptions,
  ): Promise<{
    summary: ViewInstance | ViewInstanceSummary;
    runtime: ManagedViewRuntime | undefined;
  }> {
    this.host.prune();
    const [runtime] = this.host.holders(id);
    const known = runtime?.getSnapshot().saved ?? this.host.listed(id);
    return {
      summary: known ?? (await this.host.store.get(id, options)),
      runtime,
    };
  }

  /**
   * What a command needs about an instance it was given only the id of: the
   * revision to write against, the definition whose list it belongs to, and
   * the open view it came through, from an open view, the last list, or the
   * store — and this reader's right to `action` it, asked only while the
   * command is still theirs (`stillCalling`, see `WriteLedger.begin`).
   */
  private async locate(
    id: string,
    action: keyof InstancePermissions,
    stillCalling: () => void,
  ): Promise<{
    revision: string;
    definitionId: string;
    scope: ViewScope;
    runtime: ManagedViewRuntime | undefined;
  }> {
    // A code-declared view is not in any store, and no store write can reach it.
    if (parseSystemInstanceId(id))
      throw new ViewCommandError(
        issue('view.system.read-only', [], { action }),
      );
    const { summary, runtime } = await readFor(
      stillCalling,
      this.found(id, {}),
    );
    this.host.guard.requireInstance(summary, action);
    return {
      revision: summary.revision,
      definitionId: summary.definitionId,
      scope: summary.scope,
      runtime,
    };
  }
}
