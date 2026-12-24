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
  defineDataset,
  type DefineDatasetSpec,
} from './define/defineDataset.js';
import { isPlainObject } from '../filter/index.js';
import type { ReadOptions, WriteOptions } from '../store/ViewStore.js';
import type { ViewDefinition } from '../model/index.js';
import type { ViewSource } from './source.js';
import type { ViewResource } from './viewEngineOptions.js';
import {
  type DatasetDirectoryEntry,
  type DatasetDirectoryList,
  type DatasetDuplicate,
  type DatasetMissing,
  type DatasetResource,
  datasetIdOf,
  standingEntries,
  type StandingEntry,
} from './datasetListing.js';
import { Generations, type Ticket } from './generations.js';

export type {
  DatasetDuplicate,
  DatasetMissing,
  DatasetResource,
} from './datasetListing.js';

/** What `DatasetResources` reads: the dataset directory, and each dataset's source. */
export interface DatasetCatalog {
  /** The datasets the service serves (`GET /wow/dataset`), and whose it misses. */
  list(options?: ReadOptions): Promise<DatasetDirectoryList>;
  /** The source of one, such as wow-client's `DatasetQueryClient`; it must describe itself. */
  source(entry: DatasetDirectoryEntry): ViewSource;
  /**
   * The host's words over one dataset (D86): its title, its noun, and its
   * fields' labels, order and narrowing (`DefineDatasetSpec.fields`).
   */
  overrides?(entry: DatasetDirectoryEntry): DatasetOverrides | undefined;
  /**
   * Where a tenant's administrators keep their wording over the datasets
   * (D91), such as wow-view-store's `WowDatasetWordings`: read whole before
   * each `refresh` registers, by definition id. A dataset's stored wording
   * stands in place of `overrides`, but for the host's `valueLabels`, which
   * no wording editor shows: they stand beside it. Given, each dataset
   * registers with an editor of its wording (`DatasetWordingEditor`).
   */
  wordings?: DatasetWordingStore;
}

/** A dataset's wording as stored, and the revision a write expects. */
export interface StoredDatasetWording {
  wording: DatasetOverrides;
  /** `'0'` for wording never written. */
  revision: string;
}

/** Where a dataset's wording is kept; see `DatasetCatalog.wordings`. */
export interface DatasetWordingStore {
  /** Every dataset's stored wording, by definition id (`{context}.{dataset}`). */
  list(
    options?: ReadOptions,
  ): Promise<ReadonlyMap<string, StoredDatasetWording>>;
  /** Writes one whole at the expected revision; answers the new revision. */
  set(
    dataset: string,
    wording: DatasetOverrides,
    revision: string,
    context: WriteOptions,
  ): Promise<string>;
}

/**
 * What a dataset's wording editor reads and writes: the fields the
 * descriptor derives, the wording in force, and a save that stores it and
 * registers the dataset again in the new words.
 */
export interface DatasetWordingEditor {
  /** The definition id, and the dataset's key in the store. */
  readonly dataset: string;
  /** The title the directory gives, before any wording. */
  readonly derivedTitle: string;
  /** The descriptor's fields in its order, labelled as derived before any wording. */
  readonly fields: readonly { name: string; label: string }[];
  /** The wording in force: the stored one, else the host's `overrides`. */
  readonly wording: DatasetOverrides;
  /** The revision a save expects. */
  readonly revision: string;
  /** Stores `wording` whole and registers the dataset again in it. */
  save(wording: DatasetOverrides, context: WriteOptions): Promise<void>;
}

/** What a host may say over a dataset's derived definition; see `DatasetCatalog.overrides`. */
export type DatasetOverrides = Partial<
  Pick<DefineDatasetSpec, 'title' | 'recordNoun' | 'fields' | 'valueLabels'>
>;

/** The part of an engine `DatasetResources` drives (`ViewEngine` is one). */
export interface DatasetRegistrar {
  readonly definitions: ReadonlyMap<string, ViewDefinition>;
  register(resource: ViewResource): void;
  unregister(definitionId: string): boolean;
}

/** What one `DatasetResources.refresh` found. */
export interface DatasetRefresh {
  /** The datasets served, in the directories' order. */
  datasets: readonly DatasetResource[];
  /** The datasets it left out because an earlier catalog serves their id. */
  duplicates: readonly DatasetDuplicate[];
  /**
   * What the refresh could not read: upstreams missed by a catalog's listing,
   * catalogs that could not be listed, stored wordings that could not be read,
   * and datasets that could not be described or registered (also when still
   * served as read before).
   */
  missing: readonly DatasetMissing[];
}

/**
 * What `DatasetResources` reads and whom it tells: the catalogs, and the
 * callbacks for what it cannot serve. Every callback is optional; one left
 * out hears nothing, and the refresh goes on as it would.
 */
export interface DatasetResourcesOptions {
  /** One service's directory, or several, the first winning a dataset two list. */
  catalogs: DatasetCatalog | readonly DatasetCatalog[];
  /** Told of a dataset that could not be described or registered; it is left as it was. */
  onError?(entry: DatasetDirectoryEntry, error: unknown): void;
  /** Told when the stored wording cannot be read; the wording read last stands. */
  onWordingError?(error: unknown): void;
  /** Told of each duplicate a refresh leaves out (`DatasetRefresh.duplicates`). */
  onDuplicate?(duplicate: DatasetDuplicate): void;
  /**
   * Told when a refresh has put what it read in force, whoever asked for it:
   * what the datasets now are, for a host that derives something from them.
   */
  onRefreshed?(refresh: DatasetRefresh): void;
  /**
   * Told when the catalog at `catalog` cannot list its datasets: the ones it
   * served stay as they were, and the refresh goes on with the others. Only
   * when no catalog can list does the refresh fail.
   */
  onCatalogError?(catalog: number, error: unknown): void;
}

const NOTHING_READ: DatasetRefresh = {
  datasets: [],
  duplicates: [],
  missing: [],
};

/** One catalog's dataset as a refresh finds it. */
interface Listed extends StandingEntry {
  readonly catalog: number;
}

/**
 * Keeps an engine's datasets in step with services' directories: each
 * `refresh` registers a dataset a directory newly lists, registers again
 * one whose entry changed (its version, its path, its words), and removes one
 * no directory lists any more. A dataset's definition id is its name,
 * `{context}.{dataset}`, and its title the directory's; a definition the host
 * registered in code under that id wins and the dataset is left out.
 *
 * Given several catalogs — several services' directories, such as the
 * analytics catalog's and a service that serves datasets of its own — it
 * serves them in one engine (D238 ⑨): a dataset two catalogs list is the
 * first one's, and the other is reported (`DatasetRefresh.duplicates`,
 * `onDuplicate`), never dropped silently. A catalog that cannot be read
 * keeps what it served and is reported (`onCatalogError`). So does an upstream
 * a catalog's listing misses (`DatasetRefresh.missing`), and neither loses a
 * dataset to another service's of the same name meanwhile, but one that may
 * have stood in for that service's (`standingEntries`).
 *
 * `refresh` answers the datasets served, the duplicates it left out and what
 * it misses (`DatasetRefresh`); a host binds routes to the datasets (`bind`,
 * `datasetBindings`) so they appear in its navigation: opening one is how a
 * reader starts a view of it.
 */
export class DatasetResources {
  private readonly catalogs: readonly DatasetCatalog[];
  private readonly held = new Map<string, DatasetResource>();
  /**
   * The wording each dataset was registered with, words and revision
   * (`wordedAs`): new words register it again, and so does a revision moved
   * on with the same words — its editor saves against the revision it was
   * made with, and kept, every save was refused as a conflict (#5473).
   */
  private readonly worded = new Map<string, string>();
  /** Which refresh is in force, and which wording read a save overtook (`Generations`). */
  private readonly generations = new Generations<string>();
  /**
   * The refresh in force, which an overtaken one answers with; every
   * refresh sets it as it starts. Before the first, nothing is served.
   */
  private latestRun: {
    run: Promise<DatasetRefresh>;
    signal?: AbortSignal;
  } = { run: Promise.resolve(NOTHING_READ) };
  /** The wording each catalog's store held when it was last read (`DatasetCatalog.wordings`). */
  private stored: ReadonlyMap<
    number,
    ReadonlyMap<string, StoredDatasetWording>
  > = new Map();
  /** What each dataset was registered from, so a new wording needs no describe. */
  private readonly derived = new Map<
    string,
    Listed & {
      source: ViewSource;
      descriptor: Parameters<typeof defineDataset>[0];
    }
  >();
  private readonly options: DatasetResourcesOptions;
  /** For whom this reads: another object once `forgetCaller` was called. */
  private calls: object = {};

  constructor(
    private readonly engine: DatasetRegistrar,
    init: DatasetResourcesOptions,
  ) {
    this.options = init;
    const { catalogs } = init;
    this.catalogs = Array.isArray(catalogs)
      ? (catalogs as readonly DatasetCatalog[])
      : [catalogs as DatasetCatalog];
    if (this.catalogs.length === 0)
      throw new Error('DatasetResources reads at least one catalog.');
  }

  /** The datasets served, in the directories' order. */
  get resources(): readonly DatasetResource[] {
    return [...this.held.values()];
  }

  /**
   * Forgets what was read for the caller so far, beside
   * `ViewEngine.forgetCaller`: the datasets and their stored wording are what
   * one caller may read. Every dataset registered is removed from the engine,
   * and a refresh or a wording save still on its way lands in nothing, the
   * refresh rejecting as one called off does; the next `refresh` registers what the next caller's catalogs list.
   */
  forgetCaller(): void {
    this.calls = {};
    this.generations.supersede(REFRESH);
    this.latestRun = { run: Promise.resolve(NOTHING_READ) };
    for (const id of this.held.keys()) this.engine.unregister(id);
    this.held.clear();
    this.worded.clear();
    this.derived.clear();
    this.stored = new Map();
  }

  /**
   * Reads every catalog and brings the engine in step with what they list;
   * answers the datasets served, the ones left out as duplicates, and what
   * the listings miss.
   *
   * The refresh last begun is the one in force. One overtaken by a later
   * one changes nothing after the read it was waiting on — no wording, no
   * dataset registered or removed — and answers what the later one answers:
   * a descriptor it asked for before the later refresh registered a newer
   * version would otherwise register the older one over it (#5472). One
   * called off by its signal changes nothing either, and rejects with the
   * abort.
   */
  async refresh(options: ReadOptions = {}): Promise<DatasetRefresh> {
    const { calls } = this;
    try {
      return await this.generations.run(REFRESH, ticket => {
        const running = this.refreshAs(options, ticket);
        this.latestRun = { run: running, signal: options.signal };
        return running;
      });
    } catch (error) {
      if (!(error instanceof Overtaken)) throw error;
      if (this.calls !== calls)
        throw new DOMException('The caller changed.', 'AbortError');
      options.signal?.throwIfAborted();
      for (;;) {
        const later = this.latestRun;
        try {
          return await later.run;
        } catch (laterError) {
          if (this.calls !== calls)
            throw new DOMException('The caller changed.', 'AbortError');
          options.signal?.throwIfAborted();
          if (!later.signal?.aborted) throw laterError;
          if (this.latestRun !== later) continue;
          return this.refresh(options);
        }
      }
    }
  }

  /** One refresh, which writes only while it is the one in force (`inForce`). */
  private async refreshAs(
    options: ReadOptions,
    ticket: Ticket<string>,
  ): Promise<DatasetRefresh> {
    const wordingMissing = await this.readWordings(options, ticket);
    const lists = await Promise.allSettled(
      this.catalogs.map(catalog => catalog.list(options)),
    );
    this.requireInForce(options, ticket);
    if (lists.every(list => list.status === 'rejected')) throw lists[0].reason;
    const servable = new Map<string, Listed>();
    const duplicates: DatasetDuplicate[] = [];
    const missing: DatasetMissing[] = [];
    lists.forEach((list, catalog) => {
      const listed = list.status === 'fulfilled' ? list.value : null;
      if (list.status === 'rejected') {
        this.options.onCatalogError?.(catalog, list.reason);
        missing.push({ kind: 'catalog', catalog, reason: list.reason });
      }
      for (const upstream of listed?.missing ?? [])
        missing.push({ kind: 'upstream', catalog, upstream });
      const standing = standingEntries(listed, this.heldOf(catalog));
      for (const { entry, unheard } of standing) {
        const id = datasetIdOf(entry);
        const kept = servable.get(id);
        if (kept) {
          duplicates.push({ id, entry, dropped: catalog, kept: kept.catalog });
          continue;
        }
        servable.set(id, { entry, unheard, catalog });
      }
    });
    missing.push(...wordingMissing);
    for (const duplicate of duplicates) this.options.onDuplicate?.(duplicate);
    for (const id of [...this.held.keys()])
      if (!servable.has(id)) {
        this.engine.unregister(id);
        this.held.delete(id);
        this.worded.delete(id);
        this.derived.delete(id);
      }
    const servedMissing = await Promise.all(
      [...servable].map(([id, listed]) =>
        this.serve(id, listed, options, ticket),
      ),
    );
    this.requireInForce(options, ticket);
    for (const missed of servedMissing) if (missed) missing.push(missed);
    const order = [...servable.keys()];
    const datasets = [...this.held.values()].sort(
      (a, b) => order.indexOf(a.id) - order.indexOf(b.id),
    );
    const refreshed = { datasets, duplicates, missing };
    this.options.onRefreshed?.(refreshed);
    return refreshed;
  }

  /** The datasets held of one catalog, each with what `standingEntries` asks of it. */
  private heldOf(catalog: number): (DatasetResource & StandingEntry)[] {
    return this.resources.flatMap(found => {
      const unheard = this.derived.get(found.id)?.unheard;
      return unheard && found.catalog === catalog
        ? [{ ...found, unheard }]
        : [];
    });
  }

  /** Whether `ticket`'s refresh is still the one in force: not called off, not overtaken. */
  private inForce(options: ReadOptions, ticket: Ticket<string>): boolean {
    return options.signal?.aborted !== true && this.generations.latest(ticket);
  }

  /** Stops a refresh no longer in force: called off, or overtaken. */
  private requireInForce(options: ReadOptions, ticket: Ticket<string>): void {
    options.signal?.throwIfAborted();
    if (!this.generations.latest(ticket)) throw new Overtaken();
  }

  /**
   * Reads the stored wording before a refresh registers; one that cannot be
   * read leaves what was read last, and is told for no dataset in particular.
   * A wording an editor saved while the read was out keeps what that save
   * confirmed: the read began before it, and its revision is gone.
   */
  private async readWordings(
    options: ReadOptions,
    ticket: Ticket<string>,
  ): Promise<DatasetMissing[]> {
    const outcomes = await Promise.all(
      this.catalogs.map(async (catalog, index) => {
        const store = catalog.wordings;
        if (!store) return null;
        try {
          return {
            ok: true as const,
            index,
            listed: await store.list(options),
          };
        } catch (error) {
          return { ok: false as const, index, error };
        }
      }),
    );
    if (!this.inForce(options, ticket)) return [];
    const read = new Map(this.stored);
    const missing: DatasetMissing[] = [];
    for (const outcome of outcomes) {
      if (!outcome) continue;
      if (!outcome.ok) {
        this.options.onWordingError?.(outcome.error);
        missing.push({
          kind: 'wordings',
          catalog: outcome.index,
          reason: outcome.error,
        });
        continue;
      }
      const { index, listed } = outcome;
      const before =
        this.stored.get(index) ?? new Map<string, StoredDatasetWording>();
      // What was listed stands, absence included: a wording no longer
      // listed is gone. Only a save of this engine confirmed after the
      // read was issued is newer than the listing, and keeps its value.
      const kept = new Map<string, StoredDatasetWording>();
      for (const id of new Set([...listed.keys(), ...before.keys()])) {
        const wording = this.generations.admit(ticket, wordingKey(index, id))
          ? listed.get(id)
          : before.get(id);
        if (wording) kept.set(id, wording);
      }
      read.set(index, kept);
    }
    this.stored = read;
    return missing;
  }

  /** A dataset's wording as its editor gets it: its catalog's stored one, else the host's. */
  private wordingOf(id: string, listed: Listed): StoredDatasetWording {
    const stored = this.stored.get(listed.catalog)?.get(id);
    const raw = stored
      ? stored.wording
      : this.catalogs[listed.catalog].overrides?.(listed.entry);
    return {
      wording: isPlainObject(raw) ? raw : {},
      revision: stored ? stored.revision : '0',
    };
  }

  /**
   * The words a dataset registers in: its wording, with the host's labels for
   * the values. The form that saves a wording neither shows nor keeps them, so
   * a stored one alone would drop them for every reader (#10475).
   */
  private registeredIn(id: string, listed: Listed): StoredDatasetWording {
    const { wording, revision } = this.wordingOf(id, listed);
    const host = this.catalogs[listed.catalog].overrides?.(listed.entry);
    if (!host?.valueLabels) return { wording, revision };
    const valueLabels = { ...wording.valueLabels, ...host.valueLabels };
    return { wording: { ...wording, valueLabels }, revision };
  }

  private async serve(
    id: string,
    listed: Listed,
    options: ReadOptions,
    ticket: Ticket<string>,
  ): Promise<DatasetMissing | null> {
    const { entry, catalog } = listed;
    const held = this.held.get(id);
    const derived = this.derived.get(id);
    if (
      derived &&
      held?.catalog === catalog &&
      JSON.stringify(held.entry) === JSON.stringify(entry) &&
      this.worded.get(id) === wordedAs(this.registeredIn(id, listed))
    ) {
      this.derived.set(id, { ...derived, ...listed });
      return null;
    }
    if (!held && this.engine.definitions.has(id)) return null;
    try {
      const source = this.catalogs[catalog].source(entry);
      const described = await source.describe?.(undefined, options);
      if (!this.inForce(options, ticket)) return null;
      if (!described || described.notModified)
        throw new Error(`Dataset [${id}] does not describe itself.`);
      const { descriptor } = described;
      this.derived.set(id, { ...listed, source, descriptor });
      this.registerWorded(id);
      return null;
    } catch (error) {
      if (!this.inForce(options, ticket)) return null;
      this.options.onError?.(entry, error);
      return { kind: 'dataset', catalog, id, entry, reason: error };
    }
  }

  /** Registers dataset `id` from what it was derived from, in the wording in force. */
  private registerWorded(id: string): void {
    const derived = this.derived.get(id);
    if (!derived) return;
    const { entry, catalog, source, descriptor } = derived;
    const current = this.wordingOf(id, derived);
    const words = this.registeredIn(id, derived);
    const title = nonBlank(entry.title) ?? entry.dataset;
    const definition = defineDataset(descriptor, {
      id,
      source: id,
      ...words.wording,
      title: nonBlank(words.wording.title) ?? title,
    });
    this.engine.register({
      definition,
      source,
      ...(this.catalogs[catalog].wordings
        ? { wording: this.editorOf(id, catalog, title, descriptor, current) }
        : {}),
    });
    this.held.set(id, { id, entry, catalog });
    this.worded.set(id, wordedAs(words));
  }

  private editorOf(
    id: string,
    catalog: number,
    derivedTitle: string,
    descriptor: Parameters<typeof defineDataset>[0],
    current: StoredDatasetWording,
  ): DatasetWordingEditor {
    const plain = defineDataset(descriptor, {
      id,
      source: id,
      title: derivedTitle,
    });
    return {
      dataset: id,
      derivedTitle,
      fields: plain.fields.map(({ name, label }) => ({ name, label })),
      wording: current.wording,
      revision: current.revision,
      save: async (wording, context) => {
        const store = this.catalogs[catalog].wordings;
        if (!store) return;
        const { calls } = this;
        const revision = await store.set(
          id,
          wording,
          current.revision,
          context,
        );
        if (this.calls !== calls) return;
        // A refresh's read of the wording that was out is older now.
        this.generations.confirm(wordingKey(catalog, id));
        const stored = new Map(this.stored);
        stored.set(
          catalog,
          new Map(this.stored.get(catalog)).set(id, { wording, revision }),
        );
        this.stored = stored;
        this.registerWorded(id);
      },
    };
  }
}

/** The key every refresh is issued under: one is in force at a time. */
const REFRESH = 'refresh';

/** The key a dataset's stored wording is judged by, within its catalog. */
function wordingKey(catalog: number, id: string): string {
  return `wording\u0000${catalog}\u0000${id}`;
}

/** What a dataset is registered in: its words and the revision its editor saves against. */
function wordedAs({ wording, revision }: StoredDatasetWording): string {
  return JSON.stringify([wording, revision]);
}

/** A non-blank string, or `undefined` when absent, blank or not a string (#8099). */
function nonBlank(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() !== '' ? value : undefined;
}

/** A refresh a later one overtook; `refresh` answers with the later one's. */
class Overtaken extends Error {}
