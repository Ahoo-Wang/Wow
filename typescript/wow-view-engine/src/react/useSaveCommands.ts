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

import { useCallback, useRef, useState } from 'react';
import {
  audienceOf,
  type Issue,
  type ViewAudience,
  type ViewInstance,
} from '../model/index.js';
import type {
  ConflictChoice,
  ViewEngine,
  ViewRuntime,
  WriteState,
} from '../runtime/index.js';
import type { ReadOptions, ViewPermissions } from '../store/ViewStore.js';
import type { SaveAsInput } from '../runtime/viewRuntimeTypes.js';
import { stopsSave } from '../runtime/dashboard/panels.js';
import { instanceAbilities, mayCreate } from '../runtime/permissions.js';
import { useBoundedPermissions } from './rolePresetContext.js';
import { useViewRuntime } from './useViewRuntime.js';
import { usePendingWrites } from './pendingWrites.js';
import { toIssue } from '../runtime/failure/issues.js';
import { sameCaller } from '../runtime/ledgerFeed.js';
import { comparePending } from '../runtime/pending.js';
import {
  createCommandQueue,
  enqueue,
  type CommandQueue,
} from './manager/queue.js';
import {
  blocksNewIntent,
  recovered,
  savesView,
  UNRECOVERED,
  type RecoveredWrite,
} from './writes.js';
import { settleOpenConditions } from './openConditions.js';
import {
  errorOf,
  failedOn,
  failureOf,
  shownFirst,
  type CommandProgress,
} from './commandProgress.js';

export type { RecoveredWrite } from './writes.js';

/** Which save commands the reader may use on the open view. @experimental */
export interface SaveAbilities {
  save: boolean;
  /** True when a copy may be made in at least one scope. */
  saveAs: boolean;
  rename: boolean;
  /**
   * The open view may move to the other audience (`instanceAbilities`).
   * Optional, as the command is: commands a host writes itself, without
   * it, offer no such move.
   */
  changeAudience?: boolean;
  delete: boolean;
  /** True when there are edits and a saved baseline to take them back to. */
  revert: boolean;
  /**
   * Which scope a copy may be made in. A dialog that offers a scope the user
   * cannot create in only lets them press Save to be refused, so it offers
   * these and defaults to the first of them.
   */
  createPersonal: boolean;
  createShared: boolean;
  /**
   * Whether a copy may be made a system view everyone sees: the host grants
   * `editSystem` (D81), whose silence is a refusal.
   */
  createSystem: boolean;
  /**
   * The views are kept in this browser alone (`ViewStore.local`): a copy is
   * saved without asking who it is for, and a saved view has no address
   * that opens it elsewhere.
   */
  local?: boolean;
}

/**
 * Where the save commands stand: whether a write is in flight, its error, and
 * whether the draft is dirty. @experimental
 */
export interface SaveCommandState {
  /** A write is in flight; a UI disables its buttons on this alone. */
  pending: boolean;
  /** The last refusal or failure, cleared when the next command starts. */
  error: Issue | null;
  /** An unresolved outcome: a conflict, a refusal, or an unknown result. */
  write: WriteState | null;
  dirty: boolean;
  /**
   * Nothing may be written right now: a write is in flight, the draft would
   * be refused, or the outcome on screen stops a new intent
   * ({@link blocksNewIntent}). One flag rather than three, because every
   * button that writes disables on all of them.
   *
   * It is deliberately coarse, so a button that has to tell the settled
   * outcomes apart — a rejection is a new attempt away, a conflict is not —
   * or that must refuse a *blind* Save while a conflict is on screen, reads
   * `write` and `hasErrors` themselves rather than this.
   */
  blocked: boolean;
  /**
   * The draft itself reports something that stops every write. Unlike
   * `blocked` it says nothing about outcomes, which is what lets a caller
   * decide for itself which of those it wants to stop on.
   *
   * For a dashboard that is an error about the board alone (`stopsSave`): a
   * panel's own trouble — a view some of its readers cannot open (D22 B), a
   * binding that no longer holds — is said on the panel and saved with it.
   */
  hasErrors: boolean;
  /**
   * Who sees the open view as it is saved: `personal` for its author alone,
   * `shared` for everyone it is shared with (a system view is `shared` too,
   * and has no save). A save in place over a shared view changes what all
   * of them see, which is what a UI asks about first; `null` with no view.
   */
  audience: ViewAudience | null;
  /**
   * The view has never been saved. Its first save is a create, which is why
   * a UI asks for a title and an audience before it rather than writing the
   * name the view opened under.
   */
  isNew: boolean;
  /**
   * Part of the draft waits for apply, so a save runs it first and writes
   * only what the source answered (`savableState`): a UI says 「应用并保存」.
   */
  applies: boolean;
  /**
   * When the last write of this view landed, by the engine's clock. A UI
   * shows a "Saved" moment from it, so it is a timestamp and not a boolean:
   * the same save twice in a row must read as two distinct moments. It is
   * cleared when the next write starts, and is `null` until one lands.
   *
   * Only a command that saved this view marks a moment. A conflict resolved
   * by `reload` settles and reloads without writing anything, and a recovered
   * `rename` or `delete` writes something that is not the config on screen —
   * both leave this where it was rather than saying "Saved" over edits that
   * were just discarded, or were never sent at all.
   */
  lastSavedAt: number | null;
}

/** A board 「放进仪表盘…」 offers: its id, its title, and its definition's. @experimental */
export interface DashboardChoice {
  id: string;
  title: string;
  definitionId: string;
  /** The dashboard definition's title, a key a surface says (`say`). */
  definitionTitle: string;
}

/**
 * What `SaveCommands.dashboards` read across the engine's dashboard
 * definitions: every saved board this reader may save in place, beside the
 * failures of any definition whose list could not be read. @experimental
 */
export interface DashboardListing {
  items: readonly DashboardChoice[];
  failed: readonly Issue[];
}

/**
 * The commands `useSaveCommands` offers: save, save as, rename and the rest. @experimental
 */
export interface SaveCommands {
  save(): Promise<ViewInstance | null>;
  saveAs(input: SaveAsInput): Promise<ViewInstance | null>;
  rename(title: string): Promise<ViewInstance | null>;
  /**
   * 设为共享／设为个人 for the open view, in place (`engine.changeAudience`,
   * R2-98): the view, moved, or `null` where it did not land — its outcome
   * is then the view's, on its band.
   */
  changeAudience?(audience: ViewAudience): Promise<ViewInstance | null>;
  /**
   * The saved boards this reader may save in place, by every dashboard
   * definition of the engine, beside the failure of any definition whose
   * list could not be read — where 「放进仪表盘…」 offers to put the open
   * view (R2-98).
   */
  dashboards?(options?: ReadOptions): Promise<DashboardListing>;
  /**
   * 放进仪表盘: the open view as one more panel on the board `boardId`
   * (`engine.addToDashboard`) — the board as saved, or `null` where it did
   * not land, the reason then this view's `error`.
   */
  addToDashboard?(dashboardId: string): Promise<ViewInstance | null>;
  delete(): Promise<boolean>;
  /** Drops the edits and puts the saved config back in force. */
  revert(): void;
  /** Replays the pending write and reports what the replay answered. */
  retry(): Promise<RecoveredWrite>;
  /**
   * Gives up on an unsettled outcome. With no argument it is the one the
   * open view is reporting; a caller that has a `WriteState` in hand passes
   * it, because a write can outlive the runtime's report of it — the engine
   * clears a runtime's outcome as it settles whichever write landed last,
   * and a copy made out of a conflict is a write of its own. A state the
   * engine no longer holds as it is — settled, or answered again, through
   * another entrance — is left alone.
   */
  abandon(write?: WriteState): void;
  /** Resolves a conflict and reports what the choice answered. */
  resolveConflict(choice: ConflictChoice): Promise<RecoveredWrite>;
  can: SaveAbilities;
  state: SaveCommandState;
}

const IDLE: CommandProgress = {
  runtime: null,
  pending: false,
  error: null,
  savedAt: null,
};

/**
 * The write commands of one open view, with the permissions that decide which
 * buttons are live.
 *
 * Every command resolves rather than rejects: the outcome lands in `state`, so
 * a click handler needs no try/catch and an unresolved write stays visible
 * until the user retries, overwrites or abandons it. @experimental
 */
export function useSaveCommands(
  engine: ViewEngine,
  runtime: ViewRuntime | null,
): SaveCommands {
  return useOwnSaveCommands(engine, runtime);
}

/**
 * {@link useSaveCommands}, keeping in `sent` the request id of every write
 * its commands left in the ledger. Not exported from the package: the
 * workbench's switch lets go only of those, and leaves a write the manager
 * sent through the view to the manager's row (#8104).
 */
export function useOwnSaveCommands(
  engine: ViewEngine,
  runtime: ViewRuntime | null,
  sent?: Set<string>,
): SaveCommands {
  const state = useViewRuntime(runtime);
  const writes = usePendingWrites(engine);
  // Command state belongs to one view. A workbench reuses this hook across
  // views, so progress and the last failure are tagged with the runtime they
  // came from and read as empty for any other.
  const [progress, setProgress] = useState<CommandProgress>(IDLE);
  // One write in flight per runtime, on the same queue the manager's rows run
  // on: a second command waits for the first rather than racing it into the
  // engine's `view.write.in-flight` refusal, which the row would then report
  // as the failure of a click that was only impatient. The tag is the runtime,
  // so a workbench that switches views starts a fresh queue instead of holding
  // the new view's first command behind the one it left. Created on the first
  // command rather than per render, and never read during one.
  const queue = useRef<CommandQueue<ViewRuntime | null> | null>(null);

  const run = useCallback(
    <T>(
      code: string,
      command: () => Promise<T>,
      fallback: T,
      // Only the caller knows whether its outcome means the store took the
      // write: a delete resolves with `false` on failure, a retry with a
      // replay that may have answered "not landed".
      landed?: (outcome: T) => boolean,
      // A replay or a conflict choice: it addresses the outcome that is in
      // the way rather than being stopped by it. See {@link guarded}.
      recovery = false,
      // A rename, audience change or delete: refused, with a sentence, while
      // the band shows an outcome the engine holds. See {@link shownFirst}.
      settleFirst = false,
    ): Promise<T> => {
      const commands = (queue.current ??=
        createCommandQueue<ViewRuntime | null>());
      const stillAsked = sameCaller(engine);
      return enqueue(commands, runtime, async () => {
        // Asked at the front of the queue rather than at the click: the
        // command ahead may be the one that turned this view `unknown`, or
        // the last thing a runtime did before it was released. Sending anyway
        // earns a `view.write.unknown-pending` refusal, and the header would
        // show it as the failure of a click that was only second — over an
        // outcome the user still has to retry or abandon.
        const shown = settleFirst ? shownFirst(engine, runtime) : null;
        if (shown) {
          setProgress({ ...IDLE, runtime, waits: shown.requestId });
          return fallback;
        }
        if (!guarded(runtime, recovery)) return fallback;
        setProgress({ runtime, pending: true, error: null, savedAt: null });
        try {
          stillAsked();
          const outcome = await command();
          if (landed?.(outcome) === true) {
            const at = engine.environment.now().getTime();
            setProgress(current =>
              current.runtime === runtime
                ? { ...current, savedAt: at }
                : current,
            );
          }
          return outcome;
        } catch (caught) {
          // A workbench reuses this hook across views; another view's command
          // may have taken the slot while this one was in flight.
          setProgress(failedOn(runtime, caught, failureOf(caught, code, sent)));
          return fallback;
        } finally {
          // A command that outlived its view leaves the next view's state
          // alone.
          setProgress(current =>
            current.runtime === runtime && current.pending
              ? { ...current, pending: false }
              : current,
          );
        }
      });
    },
    [engine, runtime, sent],
  );

  const own = progress.runtime === runtime ? progress : IDLE;

  const permissionsOf = useBoundedPermissions(engine);
  const instanceId = state?.saved?.id ?? null;
  // Store permissions for the open view, bounded by `ViewHost.rolePreset` (#10471).
  const permissions = runtime ? permissionsOf(runtime.definition.id) : null;
  // Asked of `instanceAbilities`, the one reading the engine's guard refuses
  // by (D4): a system view is read-only unless the store keeps it and the
  // host grants `editSystem` (D81).
  const instance =
    permissions && state?.saved
      ? instanceAbilities(state.saved, permissions)
      : null;
  const creating =
    state !== null &&
    permissions !== null &&
    mayCreate(permissions, state.scope);
  // A copy is a create, so it needs the create permission of the scope it is
  // headed for — not of the scope the open view happens to sit in.
  const createPersonal = state !== null && permissions?.createPersonal === true;
  const createShared = state !== null && permissions?.createShared === true;
  const createSystem =
    state !== null && permissions !== null && mayCreate(permissions, 'system');

  // A new path that stores or runs an analysis's draft settles first: a
  // condition block open and naming nothing writes the empty group, and
  // admission refuses what would otherwise count every record
  // (`openConditions.ts`, #7918).
  const save = useCallback(() => {
    settleOpenConditions(runtime);
    return runtime
      ? run('view.save.failed', () => engine.save(runtime), null, landedSave)
      : Promise.resolve(null);
  }, [engine, runtime, run]);

  const saveAs = useCallback(
    (input: SaveAsInput) => {
      settleOpenConditions(runtime);
      return runtime
        ? run(
            'view.save-as.failed',
            () => engine.saveAs(runtime, input),
            null,
            landedSave,
          )
        : Promise.resolve(null);
    },
    [engine, runtime, run],
  );

  const { rename, changeAudience, remove, addToDashboard, dashboards } =
    useInstanceWrites(engine, instanceId, run);

  const retry = useCallback(() => {
    if (!runtime) return Promise.resolve(UNRECOVERED);
    // What the write was for, read before the replay settles it and clears
    // it: a replay does write, but only a create or a save writes the config
    // on screen, and only that is a "View saved" moment.
    const action = runtime.getSnapshot().write?.payload.action;
    return run(
      'view.retry.failed',
      // A delete resolves with nothing, which still means it landed; a
      // recovered create, save or rename carries the instance it produced.
      () =>
        engine.retryWrite(runtime).then(it => recovered(it, savesView(action))),
      UNRECOVERED,
      wroteStore,
      true,
    );
  }, [engine, runtime, run]);

  const abandon = useCallback(
    (write?: WriteState) => {
      if (!runtime) return;
      // Only the very state the caller drew: one that took its request id
      // since, or was settled through another entrance, is not the caller's
      // to let go (#8104). The band is drawn from the runtime's report, which
      // has moved with the ledger already.
      if (write && engine.pendingWrites().get(write.requestId) !== write)
        return;
      // Abandoning is the user acting now, not an old callback arriving late,
      // so its outcome takes the slot however it is held.
      try {
        // By its own handle when the caller named one: the runtime may have
        // stopped reporting it, and the engine would then answer that nothing
        // is pending while the write is still in its map.
        engine.abandonWrite(write ? { id: write.requestId } : runtime);
        // Giving up on an outcome is not a write, so it leaves the moment an
        // earlier one landed alone.
        setProgress(current => ({
          runtime,
          pending: false,
          error: null,
          savedAt: current.runtime === runtime ? current.savedAt : null,
        }));
      } catch (caught) {
        setProgress({
          ...IDLE,
          runtime,
          error: toIssue(caught, 'view.abandon.failed'),
        });
      }
    },
    [engine, runtime],
  );

  const resolveConflict = useCallback(
    (choice: ConflictChoice) => {
      if (!runtime) return Promise.resolve(UNRECOVERED);
      const action = runtime.getSnapshot().write?.payload.action;
      return run(
        'view.resolve.failed',
        // Both a reload and an overwrite resolve only when they landed, but
        // only an overwrite of a create or a save saves this view: a reload
        // takes the stored state and discards the draft, and an overwritten
        // rename moves a title rather than the config — timing either as a
        // save would put "View saved" on screen over edits still unsaved.
        () =>
          engine
            .resolveConflict(runtime, choice)
            .then(it =>
              recovered(it, choice === 'overwrite' && savesView(action)),
            ),
        UNRECOVERED,
        wroteStore,
        true,
      );
    },
    [engine, runtime, run],
  );

  const revert = useCallback(() => runtime?.revert(), [runtime]);

  const hasErrors =
    runtime !== null && stopsSave(runtime.kind, state?.issues ?? []);

  return {
    save,
    saveAs,
    rename,
    changeAudience,
    // Only where there is a board to put it on: an engine with a dashboard
    // definition whose boards this reader makes, and a view that is not a
    // board itself. A host whose only board is a system one (an overview
    // it ships) offers nothing: the dialog could only say there is none.
    ...(instanceId &&
    runtime?.kind !== 'dashboard' &&
    [...engine.definitions.values()].some(
      one =>
        one.kind === 'dashboard' &&
        (permissionsOf(one.id).createPersonal ||
          permissionsOf(one.id).createShared),
    )
      ? { dashboards, addToDashboard }
      : {}),
    delete: remove,
    revert,
    retry,
    abandon,
    resolveConflict,
    can: {
      // An unsaved view needs the create permission for its own scope; a saved
      // one needs the permission that belongs to the instance.
      save: (state?.saved ? instance?.save : creating) === true,
      saveAs: createPersonal || createShared || createSystem,
      rename: instance?.rename === true,
      changeAudience: instance?.changeAudience === true,
      delete: instance?.delete === true,
      // Reverting writes nothing and needs no permission — it only puts back
      // what the store already holds.
      revert: state?.dirty === true && state.saved !== null,
      createPersonal,
      createShared,
      createSystem,
      ...(permissions?.local === true ? { local: true } : {}),
    },
    state: {
      pending: own.pending,
      error: errorOf(writes, runtime, state?.write ?? null, own),
      write: state?.write ?? null,
      dirty: state?.dirty ?? false,
      blocked: own.pending || blocksNewIntent(state?.write) || hasErrors,
      hasErrors,
      audience: state ? audienceOf(state.scope) : null,
      isNew: state !== null && state.saved === null,
      applies:
        state !== null &&
        runtime?.kind !== 'dashboard' &&
        comparePending(state.draft, state.applied, state.issues).pending,
      lastSavedAt: own.savedAt,
    },
  };
}

/**
 * Whether a command that has reached the front of the queue may still go.
 *
 * A recovery always may: it is the very outcome in the way being answered.
 * Anything else is a new intent, and what stops it here is exactly what
 * {@link blocksNewIntent} stopped the click by — read again, because the
 * command ahead of this one may have turned the view `unknown` since. A
 * runtime released while this waited has nothing left to write to, and every
 * command on it is a no-op, so it is not worth an error either. Skipping
 * resolves the command's own fallback, which is what "nothing happened"
 * already reads as.
 */
function guarded(runtime: ViewRuntime | null, recovery: boolean): boolean {
  if (runtime === null || runtime.disposed) return false;
  return recovery || !blocksNewIntent(runtime.getSnapshot().write);
}

/** A save or a copy that produced an instance is one the store took. */
function landedSave(instance: ViewInstance | null): boolean {
  return instance !== null;
}

/**
 * A replay or a conflict choice marks a moment only when it saved this view.
 * Landing is not enough: `reload` settles the conflict by taking the stored
 * state, and nothing of the user's was saved.
 */
function wroteStore(write: RecoveredWrite): boolean {
  return write.written;
}

/** The run every command goes through (`useSaveCommands`'s `run`). */
type Run = <T>(
  code: string,
  command: () => Promise<T>,
  fallback: T,
  landed?: (outcome: T) => boolean,
  recovery?: boolean,
  settleFirst?: boolean,
) => Promise<T>;

/**
 * The writes addressed to the open view by its id — rename, 设为共享／设为个人
 * and delete — each a no-op answer while no saved view is open.
 */
function useInstanceWrites(
  engine: ViewEngine,
  instanceId: string | null,
  run: Run,
) {
  const permissionsOf = useBoundedPermissions(engine);
  const rename = useCallback(
    (title: string) =>
      instanceId
        ? run(
            'view.rename.failed',
            () => engine.rename(instanceId, title),
            null,
            undefined,
            false,
            true,
          )
        : Promise.resolve(null),
    [engine, instanceId, run],
  );
  const changeAudience = useCallback(
    (audience: ViewAudience) =>
      instanceId
        ? run(
            'view.changeAudience.failed',
            () => engine.changeAudience(instanceId, audience),
            null,
            undefined,
            false,
            true,
          )
        : Promise.resolve(null),
    [engine, instanceId, run],
  );
  const remove = useCallback(
    () =>
      instanceId
        ? run(
            'view.delete.failed',
            () => engine.delete(instanceId).then(() => true),
            false,
            undefined,
            false,
            true,
          )
        : Promise.resolve(false),
    [engine, instanceId, run],
  );
  const addToDashboard = useCallback(
    (dashboardId: string) =>
      instanceId
        ? run(
            'view.addToDashboard.failed',
            () => engine.addToDashboard(dashboardId, instanceId),
            null,
          )
        : Promise.resolve(null),
    [engine, instanceId, run],
  );
  const dashboards = useCallback(
    (options?: ReadOptions) => boardsOf(engine, permissionsOf, options),
    [engine, permissionsOf],
  );
  return { rename, changeAudience, remove, addToDashboard, dashboards };
}

/** Every saved board this reader may save in place, beside any failed list. */
async function boardsOf(
  engine: ViewEngine,
  permissionsOf: (definitionId: string) => ViewPermissions,
  options?: ReadOptions,
): Promise<DashboardListing> {
  const items: DashboardChoice[] = [];
  const failed: Issue[] = [];
  for (const definition of engine.definitions.values()) {
    if (definition.kind !== 'dashboard') continue;
    try {
      const permissions = permissionsOf(definition.id);
      const listing = await engine.list(definition.id, options);
      if (listing.failed) failed.push(listing.failed);
      for (const item of listing.items)
        if (instanceAbilities(item, permissions).save)
          items.push({
            id: item.id,
            title: item.title,
            definitionId: definition.id,
            definitionTitle: definition.title,
          });
    } catch (error) {
      if (options?.signal?.aborted) throw error;
      failed.push(toIssue(error, 'view.list.failed'));
    }
  }
  return { items, failed };
}
