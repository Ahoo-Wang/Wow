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
 * `auto` asks the remote store what it can do first. Every read and write
 * waits for that answer and goes to the store it chose; a question that gets
 * no answer fails the read or the write that waited on it, and is asked again
 * by the next. A store the host gave is never replaced: a server that has none
 * fails `ready()` and every call alike, and is no reason to keep the views
 * somewhere else.
 */

import {
  isSystemInstanceId,
  ViewStoreError,
  type ViewScope,
} from '../../model/index.js';
import { ALLOW_ALL } from '../../runtime/permissions.js';
import {
  probeRemoteViewStoreCapabilities,
  viewPermissionsFromCapabilities,
  type CapabilityAwareViewStore,
  type ViewStoreCapabilitiesSnapshot,
} from '../../runtime/viewStoreCapabilities.js';
import { ephemeralViewStore } from '../../store/ephemeralViewStore.js';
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

/** What both answers allow: silence allows, but for what reaches everyone. */
function bothAllow(
  left: ViewPermissions,
  right: ViewPermissions,
): ViewPermissions {
  return {
    createPersonal: left.createPersonal && right.createPersonal,
    createShared: left.createShared && right.createShared,
    reorder: left.reorder && right.reorder,
    setDefault: left.setDefault && right.setDefault,
    editSystem: left.editSystem === true && right.editSystem === true,
    editDatasetWording:
      left.editDatasetWording === true && right.editDatasetWording === true,
    instance: id => {
      const one = left.instance(id);
      const other = right.instance(id);
      return {
        save: one.save && other.save,
        rename: one.rename && other.rename,
        delete: one.delete && other.delete,
        changeAudience:
          one.changeAudience !== false && other.changeAudience !== false,
      };
    },
  };
}

/**
 * `promise`, left by whoever's `signal` aborts: the work goes on for the
 * others waiting on it.
 */
export function waitedBy<T>(
  promise: Promise<T>,
  signal: AbortSignal | undefined,
): Promise<T> {
  if (!signal) return promise;
  return new Promise<T>((resolve, reject) => {
    const leave = () => reject(signal.reason as Error);
    if (signal.aborted) {
      leave();
      return;
    }
    signal.addEventListener('abort', leave, { once: true });
    promise.then(resolve, reject).finally(() => {
      signal.removeEventListener('abort', leave);
    });
  });
}

/**
 * Work many wait on and one starts: the last asking's answer, or a new asking
 * after one that failed.
 */
export function askedOnce<T>(
  ask: () => Promise<T>,
): (options?: ReadOptions) => Promise<T> {
  let asked: Promise<T> | null = null;
  return (options = {}) => {
    if (asked === null) {
      const asking = ask();
      asked = asking;
      asking.catch(() => {
        if (asked === asking) asked = null;
      });
    }
    return waitedBy(asked, options.signal);
  };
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
 * and a permission is asked per id.
 */
function scopesSeen(store: ViewStore): {
  store: ViewStore;
  scopeOf: (id: string) => ViewScope | undefined;
} {
  const scopes = new Map<string, ViewScope>();
  const seen = <T extends { id: string; scope: ViewScope }>(view: T): T => {
    scopes.set(view.id, view.scope);
    return view;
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
        const page = await store.list(definitionId, options);
        page.items.forEach(seen);
        return page;
      },
      get: async (id, options) => seen(await store.get(id, options)),
      create: async (input, options) =>
        seen(await store.create(input, options)),
      save: async (id, config, revision, options) =>
        seen(await store.save(id, config, revision, options)),
      rename: async (id, title, revision, options) =>
        seen(await store.rename(id, title, revision, options)),
      ...(changeAudience
        ? {
            changeAudience: async (id, audience, revision, options) =>
              seen(
                await changeAudience.call(
                  store,
                  id,
                  audience,
                  revision,
                  options,
                ),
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

/** The store of an app made with `options`. */
export function appStoreOf(options: WowViewAppOptions): AppStore {
  const spec: WowViewAppStoreOption = options.store ?? 'local';
  const namespace = options.callerKey
    ? `wow-app:${options.callerKey}`
    : 'wow-app:default';
  const disposing = new AbortController();
  const local = (
    name = namespace,
    more: LocalViewStoreOptions = {},
  ): DecidedStore => {
    const store = localViewStore(name, { portable: true, ...more });
    // One made after the app was disposed is let go at once.
    if (disposing.signal.aborted) store.dispose();
    else
      disposing.signal.addEventListener('abort', () => store.dispose(), {
        once: true,
      });
    return { store, tier: 'local', capabilities: null };
  };
  const ephemeral = (
    seed?: Parameters<typeof ephemeralViewStore>[0],
  ): DecidedStore => ({
    store: ephemeralViewStore(seed),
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
  // With no remote store there is nothing a probe could choose.
  if (spec === 'auto') return known(local());
  if (isViewStore(spec)) return givenStore(spec, disposing.signal, dispose);
  if (spec.kind === 'ephemeral') return known(ephemeral({ seed: spec.seed }));

  const browser = () => {
    const { storage, events, portable } = spec;
    const seed = spec.kind === 'local' ? spec.seed : undefined;
    return local(spec.namespace ?? namespace, {
      ...(portable === undefined ? {} : { portable }),
      ...(seed ? { seed } : {}),
      ...(storage ? { storage } : {}),
      ...(events === undefined ? {} : { events }),
    });
  };
  if (spec.kind === 'local') return known(browser());

  const fallback = () =>
    spec.fallback === 'ephemeral' ? ephemeral() : browser();
  const { remote } = spec;
  if (!remote) return known(fallback());
  return chosenStore(async () => {
    const probing = { signal: disposing.signal };
    const capabilities = remote.capabilities
      ? await remote.capabilities(probing)
      : await probeRemoteViewStoreCapabilities(
          options.fetcher,
          options.basePath,
          probing,
        );
    if (!capabilities.available) return { ...fallback(), capabilities };
    const { store, scopeOf } = scopesSeen(remote);
    const permissions = permissionsUnder(remote, capabilities, scopeOf);
    return {
      store: { ...store, permissions },
      tier: 'remote',
      capabilities,
    };
  }, dispose);
}

/**
 * A store the host gave: the app's, whatever its server answers. What the
 * server lets the caller do is asked first, by `ready()` or by the first call
 * of the store: a server that has no such store fails them all, until one
 * asking finds it; one that could not be asked leaves it to the store's own
 * answers, and is asked again by the next.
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
  const { store, scopeOf } = scopesSeen(given);
  const none = () => UNDECIDED;
  const ofHost = (definitionId: string): ViewPermissions =>
    given.permissions?.(definitionId) ?? ALLOW_ALL;
  let permissions: (definitionId: string) => ViewPermissions = none;
  let absent = false;
  let decided: DecidedStore | null = null;
  const decide = askedOnce(async (): Promise<DecidedStore> => {
    if (decided) return decided;
    let capabilities: ViewStoreCapabilitiesSnapshot;
    try {
      capabilities = await given.capabilities!({ signal: disposed });
    } catch (error) {
      if (!absent) permissions = ofHost;
      throw error;
    }
    absent = !capabilities.available;
    permissions = absent
      ? none
      : permissionsUnder(given, capabilities, scopeOf);
    if (absent)
      throw new ViewStoreError(
        'UNAVAILABLE',
        'The view store given to createWowViewApp is not available on its server.',
      );
    return (decided = { store: asking, tier, capabilities });
  });
  const asked = async (options?: ReadOptions): Promise<ViewStore> => {
    try {
      await decide(options);
    } catch (error) {
      if (absent || options?.signal?.aborted) throw error;
    }
    return store;
  };
  const asking: ViewStore = {
    ...(store.local ? { local: true } : {}),
    ...callsOver(asked),
    ...(store.changeAudience
      ? {
          changeAudience: async (id, audience, revision, options) => {
            await asked(options);
            return store.changeAudience!(id, audience, revision, options);
          },
        }
      : {}),
    permissions: definitionId => permissions(definitionId),
  };
  return { store: asking, decide, dispose };
}

/** Every read and write of a store, each made on the one `chosen` answers. */
function callsOver(
  chosen: (options?: ReadOptions) => Promise<ViewStore>,
): Omit<ViewStore, 'local' | 'permissions' | 'changeAudience'> {
  return {
    list: async (definitionId, options) =>
      (await chosen(options)).list(definitionId, options),
    get: async (id, options) => (await chosen(options)).get(id, options),
    create: async (input, options) =>
      (await chosen(options)).create(input, options),
    save: async (id, config, revision, options) =>
      (await chosen(options)).save(id, config, revision, options),
    rename: async (id, title, revision, options) =>
      (await chosen(options)).rename(id, title, revision, options),
    delete: async (id, revision, options) =>
      (await chosen(options)).delete(id, revision, options),
    getPreferences: async (definitionId, options) =>
      (await chosen(options)).getPreferences(definitionId, options),
    setPreferences: async (definitionId, preferences, options) =>
      (await chosen(options)).setPreferences(
        definitionId,
        preferences,
        options,
      ),
  };
}

/** A store chosen by `choose`, every call waiting for the choice. */
function chosenStore(
  choose: () => Promise<DecidedStore>,
  dispose: () => void,
): AppStore {
  let decided: DecidedStore | null = null;
  const decide = askedOnce(async () => (decided ??= await choose()));
  const chosen = async (options?: ReadOptions) => (await decide(options)).store;
  return {
    decide,
    dispose,
    store: {
      // What the store is and may do, as its members say once it is chosen.
      get local() {
        return decided?.store.local;
      },
      get changeAudience() {
        const store = decided?.store;
        return store?.changeAudience?.bind(store);
      },
      permissions: definitionId =>
        decided === null
          ? UNDECIDED
          : (decided.store.permissions?.(definitionId) ?? ALLOW_ALL),
      ...callsOver(chosen),
    },
  };
}
