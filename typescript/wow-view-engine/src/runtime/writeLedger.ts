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

import {
  isViewStoreError,
  type Issue,
  type ViewInstance,
  type ViewScope,
  type ViewStoreError,
  type ViewPreferences,
} from '../model/index.js';
import { issue } from '../filter/index.js';
import { listParam } from '../model/issue.js';
import { storeCodeWord } from './failure/issues.js';
import {
  callerChanged,
  LedgerFeed,
  type SettledWriteOutcome,
} from './ledgerFeed.js';
import { newRequestId } from './requestId.js';
import type { ViewStore, WriteOptions } from '../store/ViewStore.js';
import type { ManagedViewRuntime, ViewRuntime } from './viewRuntimeTypes.js';
import type { ViewChange } from './viewChanges.js';
import { requireSystemPanels, type ReferenceOf } from './publish.js';
import { applyWriteEffect } from './writeEffects.js';
import {
  ViewCommandError,
  ViewWriteError,
  type WriteHandle,
  type WritePayload,
  type WriteState,
} from './write.js';

/** What a write command is addressed to: an open view, or a handle. */
export type WriteTarget = ViewRuntime | WriteHandle;

/**
 * What the reader chose when a save met a newer version: reload it, or
 * overwrite it.
 */
export type ConflictChoice = 'reload' | 'overwrite';

/** Everything a write can hand back, by action. */
export type WriteResult = ViewInstance | ViewPreferences | void;

/**
 * What the ledger cannot reach on its own.
 *
 * A write's outcome belongs to the ledger, but a *confirmed* write also moves
 * things the ledger does not own: the engine's summary and preference caches,
 * and the other open views of the same instance. The engine hands those over
 * as these few calls rather than letting the ledger hold its registry.
 */
export interface WriteLedgerHost {
  /** The port every write goes to. */
  readonly store: ViewStore;
  /** Makes a write's request id; overridden in tests to keep them readable. */
  newRequestId?(): string;
  /** Remembers the summary of an instance the store has just confirmed. */
  noteInstance(instance: ViewInstance): void;
  /** Forgets a deleted instance and closes every open view of it, `owner` first. */
  dropInstance(id: string, owner: ManagedViewRuntime | undefined): void;
  /** Remembers preferences the store has just confirmed. */
  notePreferences(definitionId: string, preferences: ViewPreferences): void;
  /** Re-reads preferences through the host, so its cache moves with them too. */
  readPreferences(definitionId: string): Promise<ViewPreferences>;
  /** Open views whose baseline is this instance. */
  holders(id: string): readonly ManagedViewRuntime[];
  /**
   * Says that a confirmed write changed what a definition's list holds. It
   * hangs off the same place the effects do, so a retry and an overwrite
   * announce what the first attempt would have.
   */
  noteChange(change: ViewChange): void;
  /** A panel's saved view, read for a board headed for the system views. */
  referenceOf: ReferenceOf;
}

/**
 * The write ledger: one account of every write that left and has not been
 * settled, keyed by its `requestId`.
 *
 * Every write leaves through `dispatch`, so the default UI and a hand-built
 * one behave the same, and every non-success outcome lands in the same three
 * recovery actions: `retryWrite`, `abandonWrite`, `resolveConflict`.
 *
 * What the ledger keeps is the *body* of the write rather than the draft it
 * came from, which is what makes those three honest: a retry and an overwrite
 * replay the original intent, so what the user asked for survives whatever
 * they edited while the request was in flight.
 */
/** Maximum number of settled request outcomes kept in memory by one ledger. */
const MAX_SETTLED = 256;

export class WriteLedger {
  private readonly host: WriteLedgerHost;
  private readonly writes = new Map<string, WriteState>();
  /**
   * Bounded outcomes of previously pending writes, by `requestId`, so an
   * entrance that still holds an id after another entrance settled it can tell
   * a confirmed landing from an abandon without copying ledger state outside
   * the ledger (#8179).
   */
  private readonly settled = new Map<string, SettledWriteOutcome>();
  /** Write targets with a request in flight; see `dispatch`. */
  private readonly inFlight = new Set<string>();
  private readonly owners = new Map<string, ManagedViewRuntime>();
  /**
   * What each write was dispatched with, by `requestId`: a retry and an
   * overwrite complete the same operation, and an overwrite asks the
   * system-board rule at the scope the first attempt did.
   */
  private readonly options = new Map<string, DispatchOptions>();
  /**
   * The request ids an attempt of which may have been carried out, until an
   * answer settles it: a refusal that is `undecided` leaves these unknown.
   */
  private readonly open = new Set<string>();
  private readonly nextRequestId: () => string;
  /** Whose writes these are: another object once `forget` was called. */
  private calls: object = {};
  /** What the UI follows of `writes`; see `ledgerFeed.ts`. */
  private readonly feed = new LedgerFeed(
    this.writes,
    this.settled,
    this.owners,
    () => this.calls,
  );

  constructor(host: WriteLedgerHost) {
    this.host = host;
    this.nextRequestId = host.newRequestId ?? newRequestId;
  }

  /** Writes still waiting for a decision, by handle id. */
  pendingWrites(): ReadonlyMap<string, WriteState> {
    return this.writes;
  }

  /**
   * The way out for a command that begins now. A command reads before it
   * writes — the revision to write against, the preferences to write over, a
   * query to wait for — and what it then sends is this caller's, so it asks
   * for this before its first wait: once another is asking (`forget`), it is
   * refused (`view.write.caller-changed`) and nothing is sent in their name.
   */
  begin(): WriteLedger['dispatch'] {
    const { calls } = this;
    return async (payload, runtime, options) => {
      this.requireCalling(calls);
      return this.dispatch(payload, runtime, options);
    };
  }

  /**
   * A new logical write: a fresh `requestId`, then the one path out. Called
   * directly only by a command that waited for nothing (`begin`).
   * `target` is a runtime the write's effect acts on that is not the one it
   * goes out through — the board a panel's view is saved from, whose own
   * writes this one must not wait behind (`applyWriteEffect`). `scope` is
   * the scope of the instance a save writes, which its caller has read: a
   * save may go out through no runtime at all (放进仪表盘).
   */
  async dispatch(
    payload: WritePayload,
    runtime: ManagedViewRuntime | undefined,
    { target, scope }: DispatchOptions = {},
  ): Promise<WriteResult> {
    // Every write of a config into the system scope — a first save, a
    // 另存为, a publish, a save in place of a system board, a panel added
    // to one, an overwrite of any of them — passes here, so a system
    // board's rule is asked once (D81). A save is asked at the scope of the
    // instance it writes, never at a runtime's; one sent without it is
    // asked as a system board's, so the rule is never skipped for want of
    // a scope.
    const saving =
      payload.action === 'save'
        ? { config: payload.config, scope: scope ?? 'system' }
        : null;
    const into = payload.action === 'create' ? payload.input : saving;
    return this.replay(
      payload,
      undefined,
      runtime,
      { target, scope: saving?.scope },
      into
        ? () =>
            requireSystemPanels(into.config, this.host.referenceOf, into.scope)
        : undefined,
    );
  }

  /**
   * Forgets every outcome, held or settled, and leaves a write in flight to
   * its caller alone: it lands in the store or not, and nothing is held of it,
   * retried, or put in a cache for whoever calls next.
   */
  forget(): void {
    this.calls = {};
    for (const [requestId, owner] of this.owners)
      if (owner.getSnapshot().write?.requestId === requestId)
        owner.setWrite(null);
    this.writes.clear();
    this.settled.clear();
    this.inFlight.clear();
    this.owners.clear();
    this.options.clear();
    this.open.clear();
    this.feed.changed();
  }

  /** Replays the original intent under its original `requestId`. */
  async retryWrite(target: WriteTarget): Promise<WriteResult> {
    const { requestId, state } = this.requireWrite(target);
    return this.replay(
      state.payload,
      requestId,
      this.owners.get(requestId),
      this.options.get(requestId) ?? {},
    );
  }

  /**
   * Drops the outcome and keeps the draft; a later save is a new intent.
   *
   * A conflict told the engine what the store holds now, and that stays
   * true whatever the reader chose: the cached summary and preferences take
   * the store's revision, so the next command given only an id — a rename
   * from the list, a reorder — is not refused against a revision already
   * known to be gone. An open view keeps its baseline: its draft was written
   * against that one, and only the reader's choice moves it.
   */
  abandonWrite(target: WriteTarget): void {
    const { requestId, state } = this.requireWrite(target);
    if (state.kind === 'conflict') {
      if (state.payload.action === 'preferences')
        this.host.notePreferences(
          state.payload.definitionId,
          state.remote as ViewPreferences,
        );
      else this.host.noteInstance(state.remote as ViewInstance);
    }
    this.settle(requestId, 'abandoned');
  }

  /**
   * `reload` takes the server's state, losing the draft; `overwrite` replays
   * the original intent against the revision the conflict reported, which is a
   * new logical write and so takes a new `requestId`.
   */
  async resolveConflict(
    target: WriteTarget,
    choice: ConflictChoice,
  ): Promise<WriteResult> {
    const { requestId, state } = this.requireWrite(target);
    if (state.kind !== 'conflict')
      throw new ViewCommandError(
        issue('view.write.not-a-conflict', [], { kind: state.kind }),
      );

    const runtime = this.owners.get(requestId);
    const options = this.options.get(requestId);
    this.settle(requestId, 'resolved');
    if (choice === 'reload') return this.reload(state, runtime);
    return this.dispatch(
      withRevision(state.payload, state.remote),
      runtime,
      options,
    );
  }

  /**
   * The one place a write leaves the engine. Success clears the outcome;
   * anything else is recorded, attached to the owning runtime and raised as a
   * `ViewWriteError` carrying its own handle.
   *
   * It takes the `requestId` rather than minting one, because a retry is the
   * same logical write and has to carry the key the first attempt used.
   */
  private async replay(
    payload: WritePayload,
    retryId: string | undefined,
    runtime: ManagedViewRuntime | undefined,
    options: DispatchOptions,
    before?: () => Promise<void>,
  ): Promise<WriteResult> {
    // One write at a time per target. Two saves of one view would carry the
    // same expected revision, so the second reports a conflict the user caused
    // by clicking twice; two first saves would each create, leaving a duplicate
    // instance and a runtime bound to only one of them. The idempotent
    // `requestId` cannot help, because each command mints its own: it dedupes
    // a retry of one write, not two writes that mean the same thing.
    const key = writeKey(payload, runtime);
    if (this.inFlight.has(key))
      throw new ViewCommandError(
        issue('view.write.in-flight', [], { action: payload.action }),
      );
    this.requireNoUnknownWrite(key, retryId);
    this.inFlight.add(key);
    const { calls } = this;

    try {
      if (before) {
        await before();
        this.requireCalling(calls);
      }
      const requestId = retryId ?? this.nextRequestId();
      const context: WriteOptions = { requestId };
      if (runtime) this.owners.set(requestId, runtime);
      this.options.set(requestId, options);
      let result: WriteResult;
      try {
        result = await this.send(payload, context);
      } catch (error) {
        const state = await this.toWriteState(
          error,
          requestId,
          payload,
          this.calls === calls,
        );
        if (this.calls !== calls) throw new ViewWriteError(state);
        // A delete that conflicts is answered by confirming again (§7.4), so
        // the summary the user confirms against is the one the store now
        // holds rather than the title and revision they asked to delete.
        if (payload.action === 'delete' && state.kind === 'conflict')
          this.host.noteInstance(state.remote as ViewInstance);
        this.writes.set(requestId, state);
        const undecided = isViewStoreError(error) ? error.undecided : undefined;
        if (state.kind !== 'unknown' || undecided === false)
          this.open.delete(requestId);
        else if (!undecided) this.open.add(requestId);
        this.feed.changed();
        if (runtime && this.mayShow(runtime, payload, requestId))
          runtime.setWrite(state);
        throw new ViewWriteError(state);
      }
      if (this.calls !== calls) return result;
      // Once the store has confirmed the write, its landing never answers for
      // the write (#8208): only `send` failures enter the store-error catch.
      applyWriteEffect(this.host, payload, result, runtime, options.target);
      this.settle(requestId, 'landed');
      return result;
    } finally {
      if (this.calls === calls) this.inFlight.delete(key);
    }
  }

  /**
   * Whether an outcome takes the open view's place for its write. The view's
   * own writes (a save, a first save, a save as) always do — the latest one
   * is what the reader is looking at. A write the manager sent through the
   * view (a rename, a change of audience, a delete) does only where nothing
   * of the view's own is waiting: a conflict the reader has not resolved yet
   * is theirs, and a failed rename from the list must not hide it.
   */
  private mayShow(
    runtime: ManagedViewRuntime,
    payload: WritePayload,
    requestId: string,
  ): boolean {
    if (payload.action === 'create' || payload.action === 'save') return true;
    const shown = runtime.getSnapshot().write;
    return (
      !shown ||
      shown.requestId === requestId ||
      !this.writes.has(shown.requestId)
    );
  }

  /** Refuses a command whose caller is no longer the one asking. */
  private requireCalling(calls: object): void {
    if (this.calls !== calls) throw callerChanged();
  }

  /** Each action against its own method on the port. */
  private send(
    payload: WritePayload,
    context: WriteOptions,
  ): Promise<WriteResult> {
    const store = this.host.store;
    switch (payload.action) {
      case 'create':
        return store.create(payload.input, context);
      case 'save':
        return store.save(
          payload.id,
          payload.config,
          payload.revision,
          context,
        );
      case 'rename':
        return store.rename(
          payload.id,
          payload.title,
          payload.revision,
          context,
        );
      case 'changeAudience':
        // Only ever dispatched over a store that has the method: the engine
        // refuses the command before anything is sent otherwise.
        return store.changeAudience!(
          payload.id,
          payload.audience,
          payload.revision,
          context,
        );
      case 'delete':
        return store.delete(payload.id, payload.revision, context);
      case 'preferences':
        return store.setPreferences(
          payload.definitionId,
          payload.next,
          context,
        );
    }
  }

  /** How a thrown write becomes an outcome the three recovery actions read. */
  private async toWriteState(
    error: unknown,
    requestId: string,
    payload: WritePayload,
    /** Whether its caller is still asking: what the store holds is read for no other. */
    asking: boolean,
  ): Promise<WriteState> {
    if (!isViewStoreError(error))
      // Anything that does not speak the port's language is treated as an
      // unknown outcome rather than a failure. It may well be a bug in the
      // adapter that will fail again on retry, and saying "unknown" about it
      // is then misleading — but the other mistake is worse: a write that
      // reached the server, reported as failed, is a view the user saves a
      // second time. Only the store can tell these apart, and it does so by
      // raising a `ViewStoreError`.
      return { kind: 'unknown', requestId, payload };

    // It says nothing of an attempt before it, which may have been carried out.
    const open = error.undecided && this.open.has(requestId);
    switch (open ? 'UNAVAILABLE' : error.code) {
      case 'UNAVAILABLE':
        // The browser's own storage would not keep it (`storage`): nothing
        // was written, and the retry that follows writes it again once
        // there is room — so it stays the retry-or-abandon outcome, but
        // says why in the reader's words rather than that the result never
        // came back.
        if (error.storage === true)
          return {
            kind: 'unknown',
            requestId,
            payload,
            issue: issue('view.write.storage', [], { reason: error.message }),
          };
        // The server answered with an error of its own: the outcome is
        // still unknown — a 5xx may come after the write — but the reader
        // is told it was the server, with its reason, not the network.
        if (error.reachable === true || open)
          return {
            kind: 'unknown',
            requestId,
            payload,
            issue: issue('view.write.unavailable.server', [], {
              reason: error.message,
            }),
          };
        return { kind: 'unknown', requestId, payload };
      case 'CONFLICT': {
        // Which of the two the error may carry is decided by what was being
        // written, not by what happens to be on the error: a preference
        // write reads `preferences` and an instance write reads `instance`,
        // so a store that filled in the wrong one reports nothing rather
        // than being believed.
        const remote =
          (payload.action === 'preferences'
            ? error.preferences
            : error.instance) ??
          (asking ? await this.fetchRemote(payload) : null);
        if (!remote)
          return {
            kind: 'rejected',
            requestId,
            payload,
            issue: issue('view.write.conflict-unreadable', []),
          };
        return { kind: 'conflict', remote, requestId, payload };
      }
      default:
        return {
          kind: 'rejected',
          requestId,
          payload,
          issue: refusalIssue(payload, error),
        };
    }
  }

  /** A store may report a conflict without the state it holds; ask for it. */
  private async fetchRemote(
    payload: WritePayload,
  ): Promise<ViewInstance | ViewPreferences | null> {
    const store = this.host.store;
    try {
      if (payload.action === 'preferences')
        return await store.getPreferences(payload.definitionId);
      if (payload.action === 'create') return null;
      return await store.get(payload.id);
    } catch {
      return null;
    }
  }

  /** The `reload` half of `resolveConflict`: take what the server holds. */
  private async reload(
    state: Extract<WriteState, { kind: 'conflict' }>,
    runtime: ManagedViewRuntime | undefined,
  ): Promise<WriteResult> {
    if (state.payload.action === 'preferences')
      return this.host.readPreferences(state.payload.definitionId);
    const remote = state.remote as ViewInstance;
    // Only a `save` was carrying a config, so only reloading that one means
    // taking the server's config and dropping the draft. A rename or a delete
    // carries no config (§7.1), and the edits the user has not saved yet are
    // not theirs to discard: the baseline moves and the draft stays.
    if (state.payload.action === 'save') runtime?.adoptSaved(remote);
    else runtime?.moveBaseline(remote);
    this.host.noteInstance(remote);
    return remote;
  }

  /** The entry a recovery action names, whether by open view or by handle. */
  private requireWrite(target: WriteTarget): {
    requestId: string;
    state: WriteState;
  } {
    const requestId = isRuntime(target)
      ? target.getSnapshot().write?.requestId
      : target.id;
    const state = requestId ? this.writes.get(requestId) : undefined;
    if (!requestId || !state)
      throw new ViewCommandError(issue('view.write.not-pending', []));
    return { requestId, state };
  }

  /**
   * An unknown outcome is a write that may have landed. Sending another to
   * the same target before it is retried or abandoned is how a first save
   * ends up as two instances, so a new intent waits; only the replay of the
   * unknown write itself, under its own `requestId`, goes through.
   */
  private requireNoUnknownWrite(key: string, replayed?: string): void {
    for (const [requestId, { kind, payload }] of this.writes) {
      if (requestId === replayed || kind !== 'unknown') continue;
      if (writeKey(payload, this.owners.get(requestId)) !== key) continue;
      const { action } = payload;
      // The id is the write to settle first, for who has only the refusal.
      throw new ViewCommandError(
        issue('view.write.unknown-pending', [], { action, requestId }),
      );
    }
  }

  /** Closes the account for one write: nothing left to retry or abandon. */
  private settle(requestId: string, outcome: SettledWriteOutcome): void {
    if (this.writes.delete(requestId)) {
      this.recordSettled(requestId, outcome);
      this.feed.changed();
    }
    const owner = this.owners.get(requestId);
    // Only if the runtime is still reporting *this* write. It may have moved
    // on to a later one — a copy made out of a conflict is a write of its own,
    // and settling the conflict behind it would take the copy's outcome off
    // the screen while the engine went on holding it.
    if (owner?.getSnapshot().write?.requestId === requestId)
      owner.setWrite(null);
    this.owners.delete(requestId);
    this.options.delete(requestId);
    this.open.delete(requestId);
  }

  /** Records a settled outcome inside a bounded FIFO map. */
  private recordSettled(requestId: string, outcome: SettledWriteOutcome): void {
    if (this.settled.has(requestId)) this.settled.delete(requestId);
    else if (this.settled.size >= MAX_SETTLED) {
      const oldest = this.settled.keys().next().value;
      if (oldest !== undefined) this.settled.delete(oldest);
    }
    this.settled.set(requestId, outcome);
  }
}

/** What a write carries besides its body and the runtime it goes out through. */
export interface DispatchOptions {
  /** A runtime the write's effect acts on that it does not go out through. */
  target?: ManagedViewRuntime;
  /** The scope of the instance a save writes. */
  scope?: ViewScope;
}

/**
 * The sentence a refusal is said in. A system view the store would not
 * create is a permission the reader lacks (`view.publish.forbidden`). An
 * audience change the store finds invalid has one reason the reader can act
 * on — a shared board shows the
 * view — so it is said with the store's reason rather than as the bare
 * 「服务端拒绝了这次写入」, and in the engine's own words around the boards'
 * titles when the store names them (`boards`): the titles stay as stored,
 * keys included, said where the sentence is shown (D2). `reason` rides along
 * for a catalogue without the sentence, which falls back to
 * `view.changeAudience.invalid`.
 */
function refusalIssue(payload: WritePayload, error: ViewStoreError): Issue {
  const reason = { reason: error.message };
  // A create into the system scope the gateway refused (D81): the reader
  // may not publish system views, which is not "you may not write this
  // view" said under a view of their own.
  if (
    payload.action === 'create' &&
    payload.input.scope === 'system' &&
    error.code === 'FORBIDDEN'
  )
    return issue('view.publish.forbidden', [], reason);
  if (payload.action !== 'changeAudience' || error.code !== 'INVALID')
    return issue(`view.write.${storeCodeWord(error)}`, [], reason);
  const boards = error.boards ?? [];
  return boards.length > 0
    ? issue('view.changeAudience.invalid.shared-boards', [], {
        ...reason,
        boards: listParam(boards),
        count: boards.length,
      })
    : issue('view.changeAudience.invalid', [], reason);
}

function isRuntime(target: WriteTarget): target is ViewRuntime {
  return typeof (target as ViewRuntime).getSnapshot === 'function';
}

/**
 * What a write contends for. A runtime is its own target — the design allows
 * one in-flight write per open view, whatever the command — and a write with
 * no runtime behind it contends for the instance or the preferences it names.
 */
function writeKey(
  payload: WritePayload,
  runtime: ManagedViewRuntime | undefined,
): string {
  if (runtime) return `runtime:${runtime.id}`;
  switch (payload.action) {
    case 'preferences':
      return `preferences:${payload.definitionId}`;
    case 'create':
      return `create:${payload.input.definitionId}:${payload.input.title}`;
    default:
      return `instance:${payload.id}`;
  }
}

/** The same intent, expecting the revision a conflict reported instead. */
function withRevision(
  payload: WritePayload,
  remote: ViewInstance | ViewPreferences,
): WritePayload {
  switch (payload.action) {
    case 'preferences':
      return {
        ...payload,
        next: { ...payload.next, revision: remote.revision },
      };
    case 'create':
      return payload;
    default:
      return { ...payload, revision: remote.revision };
  }
}
