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

import { isOwnedPanel, isViewPanel, panelsOf } from '../dashboard/index.js';
import {
  isViewStoreError,
  sameJson,
  type DashboardViewConfig,
  type ViewInstance,
  type ViewPreferences,
  type ViewScope,
} from '../model/index.js';
import { isManagedBoard, type ManagedViewRuntime } from './viewRuntimeTypes.js';
import type { WritePayload, WriteState } from './write.js';
import type { WriteLedgerHost, WriteResult } from './writeLedger.js';

/** What a write carries besides its body and the runtime it goes out through. */
export interface DispatchOptions {
  /** A runtime the write's effect acts on that it does not go out through. */
  target?: ManagedViewRuntime;
  /** The scope of the instance a save writes. */
  scope?: ViewScope;
  /** Where the runtime it goes out through stood when it was first sent. */
  ownerBaseline?: string;
}

/**
 * What a confirmed write changes. It hangs off the payload rather than the
 * command, so replaying an intent as a retry or an overwrite advances the
 * same baseline, and completes the same operation, the first attempt would
 * have: an effect left after the first attempt's `await` was lost with its
 * answer, and a retry that recovered the write left the operation half
 * done (#5478).
 *
 * `target` is the runtime the operation acts on besides the one the write
 * went out through — the board a panel's view was saved from. `retryId` is
 * the request a retry sent again: its answer may be what the first attempt
 * left, long before.
 */
export function applyWriteEffect(
  host: WriteLedgerHost,
  payload: WritePayload,
  result: WriteResult,
  runtime: ManagedViewRuntime | undefined,
  { target, ownerBaseline }: DispatchOptions,
  retryId?: string,
): void {
  switch (payload.action) {
    case 'create': {
      const instance = result as ViewInstance;
      // Met since, and what it is now is not known: this may be older.
      const late = host.knownRevision?.(instance.id) === null || undefined;
      host.noteInstance(instance, null, late);
      if (payload.intent === 'first-save') runtime?.markSaved(instance);
      if (payload.panel) promotePanel(target, payload.panel, instance);
      announce(host, 'create', instance);
      return;
    }
    case 'save':
    case 'rename':
    case 'changeAudience': {
      const instance = result as ViewInstance;
      const from = payload.revision;
      // Met since, and what it is now is not known: a retry's answer may be
      // older and does not settle that, where a first attempt's is news.
      const late =
        (retryId !== undefined && host.knownRevision?.(instance.id) === null) ||
        undefined;
      host.noteInstance(instance, from, late);
      // Every open view of this instance moves to the new baseline, not
      // only the one the command came through: the same view open twice
      // would otherwise keep a revision nobody can write against. One that
      // stands on neither the revision written from nor the one landed
      // (`follows`) is left where it is: a retry answers what its first
      // attempt left, which may be older than what that view has read
      // since. The view it was sent through may also stand where it did then
      // (an overwrite is written from what the conflict told). Only a save is
      // the view's own write, and only it is marked saved — which settles the
      // view's outcome and, on a board, starts its history again. A rename or
      // a change of audience carries no config: it moves the baseline and
      // leaves the draft, the board's undo and any write of the view's own
      // still waiting as they were.
      const advances = (it: ManagedViewRuntime) =>
        follows(it, from, instance) ||
        (it === runtime && baselineOf(it) === ownerBaseline);
      if (payload.action === 'save' && runtime && advances(runtime))
        runtime.markSaved(instance);
      const added = payload.action === 'save' ? payload.addedPanel : undefined;
      for (const holder of host.holders(instance.id)) {
        if (!advances(holder)) continue;
        if (added !== undefined) addedToBoard(holder, instance, added);
        else if (payload.action !== 'save' || holder !== runtime)
          holder.moveBaseline(instance);
      }
      announce(host, payload.action, instance);
      return;
    }
    case 'delete':
      // Preferences keep the id; the next write of them leaves out its tab,
      // and the next reorder its place (`PreferenceCommands`).
      host.dropInstance(payload.id, payload.definitionId, runtime);
      host.noteChange({
        definitionId: payload.definitionId,
        kind: 'delete',
        id: payload.id,
      });
      return;
    case 'preferences':
      host.notePreferences(payload.definitionId, result as ViewPreferences);
  }
}

/**
 * Whether an open view's baseline is the one a confirmed write moved: the
 * revision it was written `from`, or the one it `landed` as already. Any
 * other is a state the write knows nothing of, and moving it would put an
 * older revision under a newer view, or take a draft for one made on what
 * another writer left. Revisions are opaque (`Generations`), so this asks
 * which one it is, never which is newer.
 */
export function follows(
  holder: ManagedViewRuntime,
  from: string | null,
  landed: ViewInstance,
): boolean {
  const revision = baselineOf(holder);
  return revision === from || revision === landed.revision;
}

/** The revision an open view stands on, if it is saved at all. */
export const baselineOf = (runtime: ManagedViewRuntime | undefined) =>
  runtime?.getSnapshot().saved?.revision;

/**
 * The instance an answer `told`, read again where a list or an open view met
 * it at neither that revision nor the one written `from`, or it was met and
 * is not known now: it may be older.
 */
export async function heldNow(
  host: WriteLedgerHost,
  from: string | null,
  told: ViewInstance,
): Promise<ViewInstance> {
  const known = host.knownRevision?.(told.id);
  const related =
    known !== null && [undefined, from, told.revision].includes(known);
  return related && host.holders(told.id).every(it => follows(it, from, told))
    ? told
    : host.store.get(told.id);
}

/**
 * What a create `told`, as the store holds it now (`heldNow`); `null` once
 * the view was deleted. Where that cannot be read, or its config is not the
 * one created, `told` stands: the next save conflicts, and overwrites nothing.
 *
 * One retried (`retryId`) is read again too where no list has shown the view:
 * it is answered with the first attempt's outcome, and nothing here has seen
 * that the view, which another tab may have deleted since, is still there.
 */
export async function createdNow(
  host: WriteLedgerHost,
  { config }: Pick<ViewInstance, 'config'>,
  told: ViewInstance,
  retryId: string | undefined,
): Promise<ViewInstance | null> {
  try {
    const unseen = retryId && host.knownRevision?.(told.id) === undefined;
    const now = unseen
      ? await host.store.get(told.id)
      : await heldNow(host, null, told);
    return sameJson(now.config, config) ? now : told;
  } catch (error) {
    return isViewStoreError(error) && error.code === 'NOT_FOUND' ? null : told;
  }
}

/**
 * The `reload` of a conflict: take what the server holds (`heldNow`), then
 * `settle` it. While that cannot be read it stays pending, and nothing moves.
 */
export async function reload(
  host: WriteLedgerHost,
  { payload, remote }: Extract<WriteState, { kind: 'conflict' }>,
  runtime: ManagedViewRuntime | undefined,
  settle: () => void,
): Promise<WriteResult> {
  if (payload.action === 'preferences') {
    settle();
    return host.readPreferences(payload.definitionId);
  }
  const from = 'revision' in payload ? payload.revision : null;
  const baseline = runtime?.getSnapshot().saved;
  const now = await heldNow(host, from, remote as ViewInstance);
  settle();
  if (now === remote) host.noteInstance(now, from, true);
  else host.noteInstance(now, null);
  if (runtime?.getSnapshot().saved !== baseline) return now; // Moved meanwhile.
  // Only a `save` was carrying a config, so only reloading that one means
  // taking the server's config and dropping the draft. A rename or a delete
  // carries no config (§7.1), and the edits the user has not saved yet are
  // not theirs to discard: the baseline moves and the draft stays.
  if (payload.action === 'save') runtime?.adoptSaved(now);
  else runtime?.moveBaseline(now);
  return now;
}

/** The actions that hand back an instance say so the same way. */
function announce(
  host: WriteLedgerHost,
  kind: 'create' | 'save' | 'rename' | 'changeAudience',
  instance: ViewInstance,
): void {
  host.noteChange({
    definitionId: instance.definitionId,
    kind,
    id: instance.id,
  });
}

/**
 * 放进仪表盘 confirmed (#5447). The board as saved is the board it was made
 * from plus one panel. An open board with nothing of its own takes it as it
 * now is. One its reader edited while the write was out keeps those edits:
 * its baseline moves to the saved revision, and the added panel is carried
 * onto its draft — placed in the draft as it is now, under the id it was
 * saved with — so the draft is that revision plus the reader's edits, and
 * the next save neither drops the panel nor loses an edit.
 *
 * That is right only because the write was this engine's own and its whole
 * change is known: one panel. A board that learns of a newer revision any
 * other way is never treated so. The command refuses a board already
 * edited, so a draft still clean here is the config the write was made
 * from; and a retry carries nothing twice — the panel goes by its id.
 */
function addedToBoard(
  holder: ManagedViewRuntime,
  saved: ViewInstance,
  panelId: string,
): void {
  // Only a board takes a panel; any other holder of the instance moves its
  // baseline, as every holder does after a save.
  if (!isManagedBoard(holder)) {
    holder.moveBaseline(saved);
    return;
  }
  if (!holder.getSnapshot().dirty) {
    holder.adoptSaved(saved);
    return;
  }
  holder.moveBaseline(saved);
  // The board saved is this board. What the store answered need not hold
  // the panel the write added — a host's store may answer it normalised, or
  // as another writer left it a moment later: then there is nothing of this
  // write to carry, and the draft differs from the board saved by the
  // reader's own edits alone.
  const board = saved.config as DashboardViewConfig;
  const added = panelsOf(board).find(entry => entry.id === panelId);
  if (added) holder.carryPanel(added);
}

/**
 * A panel's view saved as a view of its own (「另存为视图」, D22 C),
 * confirmed: the panel shows the new view from now on — after the first
 * attempt and after a retry that recovered the create alike. Only while the
 * board is open and the panel still shows what was saved: one removed, or
 * pointed at another view meanwhile, is the reader's later word. Done once:
 * a panel already showing the new view is left as it is.
 */
function promotePanel(
  board: ManagedViewRuntime | undefined,
  { id, shows }: { id: string; shows: string | null },
  instance: ViewInstance,
): void {
  if (!isManagedBoard(board) || board.disposed) return;
  const panel = board.getSnapshot().draft.panels.find(entry => entry.id === id);
  const stillShows =
    shows === null
      ? isOwnedPanel(panel)
      : isViewPanel(panel) &&
        panel.owned === undefined &&
        panel.instanceId === shows;
  if (stillShows) board.referToSaved(id, instance);
}

/**
 * Everything a write contends for: two writes that share one of these
 * (`meet`) may not be out at once, nor may one follow another whose outcome
 * is unknown.
 *
 * An open view is a target of its own: the design allows one in-flight write
 * per open view, whatever the command. What the write names is one too,
 * whether or not it goes out through a view: a saved view renamed from the
 * list is the instance its open view saves, and one open twice is still one
 * in the store. A create names nothing yet, so one through a view contends
 * for that view alone, and one through none for the title it gives.
 */
export function writeKeys(
  payload: WritePayload,
  runtime: ManagedViewRuntime | undefined,
): readonly string[] {
  const through = runtime ? [`runtime:${runtime.id}`] : [];
  switch (payload.action) {
    case 'preferences':
      return [...through, `preferences:${payload.definitionId}`];
    case 'create':
      return runtime
        ? through
        : [`create:${payload.input.definitionId}:${payload.input.title}`];
    default:
      return [...through, `instance:${payload.id}`];
  }
}

/** Whether two writes contend for the same thing (`writeKeys`). */
export function meet(a: readonly string[], b: readonly string[]): boolean {
  return a.some(key => b.includes(key));
}
