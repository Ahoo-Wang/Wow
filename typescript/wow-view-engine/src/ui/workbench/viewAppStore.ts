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
 * The store of an app `createWowViewApp` makes: which one it is, decided
 * once, before any view is read or written through it, and never moved.
 *
 * `auto` asks the remote store what it can do first (`capabilities`); one that
 * cannot say is used as it is, and no other route is asked about it. Every read
 * and write waits for that answer and goes to the store it chose; a question
 * that gets no answer fails the read or the write that waited on it, and is
 * asked again by the next. A store the host gave is never replaced: a server
 * that has none fails `ready()` and every call alike, and is no reason to keep
 * the views somewhere else.
 *
 * The decision is one caller's (`perCaller`): `forgetCaller` drops it with
 * everything it was told by, and the next one's first call asks again.
 */

import {
  isSystemInstanceId,
  ViewStoreError,
  type ViewInstance,
  type ViewScope,
} from '../../model/index.js';
import {
  callerChangedAbort,
  Lifetime,
  waitedBy,
} from '../../runtime/lifetime.js';
import { ALLOW_ALL, bothAllow } from '../../runtime/permissions.js';
import {
  viewPermissionsFromCapabilities,
  type CapabilityAwareViewStore,
  type ViewStoreCapabilitiesSnapshot,
} from '../../runtime/viewStoreCapabilities.js';
import { MemoryViewStore } from '../../store/MemoryViewStore.js';
import {
  localViewStore,
  type LocalViewStoreOptions,
} from '../../store/localViewStore.js';
import type {
  InstancePermissions,
  ReadOptions,
  ViewPermissions,
  ViewStore,
} from '../../store/ViewStore.js';
import type {
  WowViewAppOptions,
  WowViewAppStoreOption,
  WowViewStoreTier,
} from './viewApp.js';
import { audienceOver, callsOver, type OnStore } from './viewAppCalls.js';

/** What an app's store was decided to be. */
export interface DecidedStore {
  readonly store: ViewStore;
  readonly tier: WowViewStoreTier;
  readonly capabilities: ViewStoreCapabilitiesSnapshot | null;
}

/** An app's store, and the question of which it is. */
export interface AppStore {
  /** What the engine is given: its calls wait for the decision. */
  readonly store: ViewStore;
  /** The decision; asked again only when the last asking failed. */
  decide(options?: ReadOptions): Promise<DecidedStore>;
  dispose(): void;
}

const NO_WRITES: InstancePermissions = Object.freeze({
  save: false,
  rename: false,
  delete: false,
  changeAudience: false,
});

/** Until the store is known, or while it is not there, nothing may be written. */
const UNDECIDED: ViewPermissions = Object.freeze({
  createPersonal: false,
  createShared: false,
  reorder: false,
  setDefault: false,
  editSystem: false,
  editDatasetWording: false,
  instance: () => NO_WRITES,
});

/** Work asked once for all who wait on it; see `askedOnce`. */
export interface Asked<T> {
  (options?: ReadOptions): Promise<T>;
  /**
   * Drops the answer held and the asking on its way, which ends for those
   * already waiting on it as it will: the next to call asks anew.
   */
  forget(): void;
}

/**
 * Work many wait on and one starts: the last asking's answer, or a new asking
 * after one that failed or was forgotten.
 */
export function askedOnce<T>(ask: () => Promise<T>): Asked<T> {
  let asked: Promise<T> | null = null;
  const wait = (options: ReadOptions = {}): Promise<T> => {
    if (asked === null) {
      const asking = ask();
      asked = asking;
      asking.catch(() => {
        if (asked === asking) asked = null;
      });
    }
    return waitedBy(asked, options.signal);
  };
  return Object.assign(wait, {
    forget() {
      asked = null;
    },
  });
}

/**
 * How long the server may take to say what its store allows: every call
 * waits for it, so it is not waited for without end.
 */
const ASKING_MS = 15_000;

/**
 * What `ask` answers of a store, or an `UNAVAILABLE` where it is no answer,
 * takes longer than `ASKING_MS`, or the app is disposed first. Once the
 * `caller` it is asked for is gone it ends as called off: what the server lets
 * one do says nothing of the next.
 */
async function capabilitiesOf(
  ask: (options: ReadOptions) => Promise<ViewStoreCapabilitiesSnapshot>,
  disposed: AbortSignal,
  caller: AbortSignal,
): Promise<ViewStoreCapabilitiesSnapshot> {
  const asking = new AbortController();
  const stop = (why: string) =>
    asking.abort(
      new ViewStoreError(
        'UNAVAILABLE',
        `The view store did not say what it allows: ${why}.`,
      ),
    );
  const onDispose = () => stop('the application was disposed');
  if (disposed.aborted) {
    onDispose();
    asking.signal.throwIfAborted();
  }
  const onForgotten = () => asking.abort(caller.reason);
  disposed.addEventListener('abort', onDispose, { once: true });
  caller.addEventListener('abort', onForgotten, { once: true });
  const timer = setTimeout(() => stop('it did not answer'), ASKING_MS);
  try {
    const { signal } = asking;
    const answer = await waitedBy(
      // One that throws rejects like any other.
      new Promise<ViewStoreCapabilitiesSnapshot>(resolve =>
        resolve(ask({ signal })),
      ),
      signal,
    );
    // Only a server that says so has no store; a malformed answer says nothing.
    if (answer?.available !== true && answer?.available !== false)
      throw new ViewStoreError(
        'UNAVAILABLE',
        'The view store did not say what it allows: the answer is no capabilities.',
      );
    return answer;
  } finally {
    clearTimeout(timer);
    disposed.removeEventListener('abort', onDispose);
    caller.removeEventListener('abort', onForgotten);
  }
}

function isViewStore(value: unknown): value is CapabilityAwareViewStore {
  return (
    typeof value === 'object' &&
    value !== null &&
    typeof (value as ViewStore).list === 'function' &&
    typeof (value as ViewStore).get === 'function'
  );
}

/**
 * Each view's audience as `store` last answered it, kept as the calls pass
 * through: what a capability is asked by, since a server answers per audience
 * and a permission is asked per id. Made for one caller (`perCaller`), whose
 * views these are.
 */
function scopesSeen(store: ViewStore): {
  store: ViewStore;
  scopeOf: (id: string) => ViewScope | undefined;
} {
  const scopes = new Map<string, ViewScope>();
  // What a write answered is newer than a list asked before it.
  const written = new Map<string, number>();
  let turn = 0;
  const seen = <T extends { id: string; scope: ViewScope }>(
    view: T,
    asked = (turn += 1),
  ): T => {
    if ((written.get(view.id) ?? 0) <= asked) scopes.set(view.id, view.scope);
    return view;
  };
  const write = async (
    sending: () => Promise<ViewInstance>,
  ): Promise<ViewInstance> => {
    const note = (view: ViewInstance) => {
      written.set(view.id, (turn += 1));
      return seen(view, turn);
    };
    try {
      return note(await sending());
    } catch (error) {
      // The view as the server holds it, moved by someone else meanwhile.
      if (error instanceof ViewStoreError && error.instance)
        note(error.instance);
      throw error;
    }
  };
  const { changeAudience } = store;
  return {
    scopeOf: id => scopes.get(id),
    store: {
      ...(store.local ? { local: true } : {}),
      ...(store.permissions
        ? { permissions: definitionId => store.permissions!(definitionId) }
        : {}),
      async list(definitionId, options) {
        const asked = (turn += 1);
        const page = await store.list(definitionId, options);
        page.items.forEach(view => seen(view, asked));
        return page;
      },
      async get(id, options) {
        const asked = (turn += 1);
        return seen(await store.get(id, options), asked);
      },
      create: (input, options) => write(() => store.create(input, options)),
      save: (id, config, revision, options) =>
        write(() => store.save(id, config, revision, options)),
      rename: (id, title, revision, options) =>
        write(() => store.rename(id, title, revision, options)),
      ...(changeAudience
        ? {
            changeAudience: (id, audience, revision, options) =>
              write(() =>
                changeAudience.call(store, id, audience, revision, options),
              ),
          }
        : {}),
      async delete(id, revision, options) {
        await store.delete(id, revision, options);
        scopes.delete(id);
      },
      getPreferences: (definitionId, options) =>
        store.getPreferences(definitionId, options),
      setPreferences: (definitionId, preferences, options) =>
        store.setPreferences(definitionId, preferences, options),
    },
  };
}

/**
 * What the caller may do with the views of `store`, whose server said
 * `capabilities`: judged by the audience of each view, one whose audience is
 * not known taking no write. What the host itself answered for the store
 * (`permissions`) holds beside it.
 */
function permissionsUnder(
  store: ViewStore,
  capabilities: ViewStoreCapabilitiesSnapshot,
  scopeOf: (id: string) => ViewScope | undefined,
): (definitionId: string) => ViewPermissions {
  const granted = viewPermissionsFromCapabilities(capabilities, scopeOf);
  const answered: ViewPermissions = {
    ...granted,
    instance: id =>
      isSystemInstanceId(id) || scopeOf(id) === undefined
        ? NO_WRITES
        : granted.instance(id),
  };
  return definitionId => {
    const host = store.permissions?.(definitionId);
    return host ? bothAllow(host, answered) : answered;
  };
}

/**
 * Encodes and joins a store namespace with an optional `callerKey` so trimming
 * or `:` separators can never merge two distinct callers onto one storage key.
 * A `callerKey` that is provided but blank is refused rather than silently
 * dropping isolation; an empty `given` namespace is left as-is for
 * `localViewStore` to refuse.
 */
function namespaceOfCaller(
  given: string,
  callerKey: string | undefined,
): string {
  const name = given.trim();
  if (callerKey === undefined) return name;
  if (callerKey.trim() === '') {
    throw new Error(
      'createWowViewApp requires a non-empty callerKey when provided.',
    );
  }
  return name === ''
    ? name
    : `${encodeURIComponent(name)}:${encodeURIComponent(callerKey)}`;
}

/** The store of an app made with `options`. */
export function appStoreOf(options: WowViewAppOptions): AppStore {
  const spec: WowViewAppStoreOption = options.store ?? 'local';
  const namespace =
    options.callerKey !== undefined
      ? namespaceOfCaller('wow-app', options.callerKey)
      : 'wow-app:default';
  const disposing = new AbortController();
  const local = (
    name = namespace,
    more: LocalViewStoreOptions = {},
  ): DecidedStore => {
    const store = localViewStore(name, more);
    // One made after the app was disposed is let go at once.
    if (disposing.signal.aborted) store.dispose();
    else
      disposing.signal.addEventListener('abort', () => store.dispose(), {
        once: true,
      });
    return { store, tier: 'local', capabilities: null };
  };
  const ephemeral = (seed?: readonly ViewInstance[]): DecidedStore => ({
    store: new MemoryViewStore(seed ? { instances: [...seed] } : {}),
    tier: 'ephemeral',
    capabilities: null,
  });
  const dispose = () => disposing.abort();
  const known = (decided: DecidedStore): AppStore => ({
    store: decided.store,
    decide: ({ signal } = {}) => waitedBy(Promise.resolve(decided), signal),
    dispose,
  });

  if (spec === 'ephemeral') return known(ephemeral());
  if (spec === 'local') return known(local());
  if (isViewStore(spec)) return givenStore(spec, disposing.signal, dispose);
  if (spec.kind === 'ephemeral') return known(ephemeral(spec.seed));

  const browser = () => {
    const { storage, events } = spec;
    const seed = spec.kind === 'local' ? spec.seed : undefined;
    const name =
      spec.namespace === undefined
        ? namespace
        : namespaceOfCaller(spec.namespace, options.callerKey);
    return local(name, {
      ...(seed ? { instances: [...seed] } : {}),
      ...(storage ? { storage } : {}),
      ...(events === undefined ? {} : { events }),
    });
  };
  if (spec.kind === 'local') return known(browser());

  // The browser's own is one for the app, whoever asks: made again for each
  // caller, every one would go on listening until the app is disposed. One in
  // memory goes with the caller whose views it holds.
  let kept: DecidedStore | null = null;
  const fallback = () =>
    spec.fallback === 'ephemeral' ? ephemeral() : (kept ??= browser());
  const { remote } = spec;
  // A store of the host's own, behind a route only it knows: what a Wow view
  // store would answer on the app's fetcher says nothing about it.
  if (!remote.capabilities)
    return known({
      store: remote,
      tier: remote.local ? 'local' : 'remote',
      capabilities: null,
    });
  return chosenStore(
    async ended => {
      const capabilities = await capabilitiesOf(
        probing => remote.capabilities!(probing),
        disposing.signal,
        ended,
      );
      if (!capabilities.available) return { ...fallback(), capabilities };
      const { store, scopeOf } = scopesSeen(remote);
      const permissions = permissionsUnder(remote, capabilities, scopeOf);
      return {
        store: { ...store, permissions },
        tier: 'remote',
        capabilities,
      };
    },
    () => remote.forgetCaller?.(),
    dispose,
  );
}

/**
 * A store the host gave: the app's, whatever its server answers. What the
 * server lets the caller do is asked first, by `ready()` or by the first call
 * of the store: a server that has no such store fails them all, until one
 * asking finds it. One that could not be asked is read all the same, takes no
 * write, for nobody knows whether it may, and is asked again by the next call.
 */
function givenStore(
  given: CapabilityAwareViewStore,
  disposed: AbortSignal,
  dispose: () => void,
): AppStore {
  const tier = given.local ? 'local' : 'remote';
  if (!given.capabilities)
    return {
      store: given,
      decide: ({ signal } = {}) =>
        waitedBy(
          Promise.resolve({ store: given, tier, capabilities: null }),
          signal,
        ),
      dispose,
    };
  const choices = perCaller((ended): GivenChoice => {
    const { store, scopeOf } = scopesSeen(given);
    const choice: GivenChoice = {
      ended,
      store,
      absent: false,
      permissions: () => UNDECIDED,
      decide: askedOnce(async (): Promise<DecidedStore> => {
        const capabilities = await capabilitiesOf(
          options => given.capabilities!(options),
          disposed,
          ended,
        );
        choice.absent = !capabilities.available;
        if (choice.absent)
          throw new ViewStoreError(
            'UNAVAILABLE',
            'The view store given to createWowViewApp is not available on its server.',
          );
        choice.permissions = permissionsUnder(given, capabilities, scopeOf);
        return { store: asking, tier, capabilities };
      }),
    };
    return choice;
  });
  const asked: OnStore = async (options, call) => {
    const choice = choices.current;
    try {
      await choice.decide(options);
    } catch (error) {
      choice.ended.throwIfAborted();
      if (choice.absent || options?.signal?.aborted) throw error;
    }
    choice.ended.throwIfAborted();
    return call(choice.store);
  };
  const asking: ViewStore = {
    ...(given.local ? { local: true } : {}),
    ...callsOver(asked),
    ...(given.changeAudience ? { changeAudience: audienceOver(asked) } : {}),
    permissions: definitionId => choices.current.permissions(definitionId),
    forgetCaller: () => {
      choices.forget();
      given.forgetCaller?.();
    },
  };
  return {
    store: asking,
    decide: options => choices.current.decide(options),
    dispose,
  };
}

/** What is held of a store for one caller, and dropped once another is asking. */
interface Choice {
  /** Aborts once another is asking: nothing of this caller's is sent after. */
  readonly ended: AbortSignal;
  /** Which store it is for them, asked once. */
  readonly decide: Asked<DecidedStore>;
}

/** A given store's: it is known, and what its server lets this caller do is not. */
interface GivenChoice extends Choice {
  /** The store, the audiences this caller's calls answered kept beside it. */
  readonly store: ViewStore;
  /** The server said it has no such store. */
  absent: boolean;
  permissions: (definitionId: string) => ViewPermissions;
}

/**
 * `make`'s answer for whoever is asking now, made anew once another is:
 * everything one caller was told — what the server lets them do, whether it
 * has a store for them, the audience of each view they saw — goes with them,
 * and a call of theirs still waiting for it is refused rather than sent in
 * the next one's name.
 */
function perCaller<C extends Choice>(
  make: (ended: AbortSignal) => C,
): { readonly current: C; forget(): void } {
  const span = new Lifetime();
  let current = make(span.signal);
  return {
    get current() {
      return current;
    },
    forget() {
      span.renew(callerChangedAbort());
      current = make(span.signal);
    },
  };
}

/** A chosen store's: which one it is, once it is known. */
interface MadeChoice extends Choice {
  decided: DecidedStore | null;
}

/**
 * A store chosen by `choose`, every call waiting for the choice. Each caller's
 * is their own: a server may have a store for one and none for the next.
 * `forgetCaller` tells the store asked, whether or not it was the one chosen,
 * or had answered yet.
 */
function chosenStore(
  choose: (ended: AbortSignal) => Promise<DecidedStore>,
  forgetCaller: () => void,
  dispose: () => void,
): AppStore {
  const choices = perCaller((ended): MadeChoice => {
    const choice: MadeChoice = {
      ended,
      decided: null,
      decide: askedOnce(async () => (choice.decided = await choose(ended))),
    };
    return choice;
  });
  const chosen: OnStore = async (options, call) => {
    const choice = choices.current;
    const { store } = await choice.decide(options);
    choice.ended.throwIfAborted();
    return call(store);
  };
  const changeAudience = audienceOver(chosen);
  return {
    decide: options => choices.current.decide(options),
    dispose,
    store: {
      // What the store is and may do, as its members say once it is chosen.
      get local() {
        return choices.current.decided?.store.local;
      },
      get changeAudience(): ViewStore['changeAudience'] {
        const { decided } = choices.current;
        // Not known yet: asked like any other call, and refused then.
        return decided && !decided.store.changeAudience
          ? undefined
          : changeAudience;
      },
      permissions: definitionId => {
        const { decided } = choices.current;
        return decided === null
          ? UNDECIDED
          : (decided.store.permissions?.(definitionId) ?? ALLOW_ALL);
      },
      forgetCaller: () => {
        choices.forget();
        forgetCaller();
      },
      ...callsOver(chosen),
    },
  };
}
