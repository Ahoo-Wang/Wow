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
  DatasetClient,
  type DatasetEntry,
  type DatasetList,
  EventQueryClient,
  fetchManifest,
  httpStatusOf,
  type Manifest,
  type QueryModelClient,
  SnapshotQueryClient,
  type WowClientOptions,
} from '@ahoo-wang/wow-client';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import type { WowCatalogModelKind } from '../core/contract.js';
import { readOptions } from './readOptions.js';
import {
  buildMissingModelError,
  type DatasetListCacheEntry,
  type DescriptorCacheEntry,
  type FindCommandResult,
  formatClientError,
  LASTING_LOOKUP_REFUSALS,
  type ListedModel,
  normalizeModelName,
  type ResolvedManifestRoute,
  toolError,
  type UncheckedLookup,
  UnlistedDatasetError,
} from './registryErrors.js';
import {
  descriptorKey,
  findManifestCommand,
  findManifestRoute,
  listedAggregate,
} from './registryPolicies.js';
import type { WowServiceEndpoint, WowToolErrorOutput } from './types.js';

export {
  buildDegradedItem,
  formatClientError,
  isDegradableCatalogError,
  normalizeModelName,
  rejectForbiddenArgs,
  toolError,
  withUncheckedWarning,
  type CommandSafetyClass,
  type FindCommandResult,
  type ListedModel,
  type ResolvedManifestCommand,
  type ResolvedManifestRoute,
  type UncheckedLookup,
} from './registryErrors.js';
export {
  classifyCommand,
  isAccessAllowed,
  isCommandAllowed,
  isRouteAllowed,
  modelAccessSubject,
  summarizeDescriptor,
} from './registryPolicies.js';

/**
 * Shared endpoint resolver and cache layer for full Manifests, dataset lists,
 * and ETag-backed {@link QueryModelDescriptor}s.
 */
export class ServiceRegistry {
  private readonly manifests = new Map<string, Manifest>();
  private readonly descriptors = new Map<string, DescriptorCacheEntry>();
  private readonly datasetLists = new Map<string, DatasetListCacheEntry>();
  /** The host's services by name: a name finds only a service the host configured. */
  private readonly services: ReadonlyMap<string, WowServiceEndpoint>;
  /** The services whose Manifest the host injected, which is never read again. */
  private readonly injected = new Set<string>();
  /** The services whose Manifest read was refused for good, and why. */
  private readonly unreadManifests = new Map<string, UncheckedLookup>();
  /** The services whose dataset list read was refused for good, and why. */
  private readonly unreadDatasetLists = new Map<string, UncheckedLookup>();

  constructor(
    services: Readonly<Record<string, WowServiceEndpoint>>,
    private readonly defaultService?: string,
  ) {
    this.services = new Map(Object.entries(services));
    for (const [name, endpoint] of this.services) {
      if (endpoint.manifest !== undefined) {
        this.manifests.set(name, endpoint.manifest);
        this.injected.add(name);
      }
    }
  }

  /** All configured logical service names. */
  get serviceNames(): readonly string[] {
    return [...this.services.keys()];
  }

  /**
   * Drops caller-scoped discovery caches (fetched Manifests, dataset lists,
   * descriptors, and remembered lookup refusals) while preserving statically
   * injected Manifests.
   */
  forgetCaller(): void {
    for (const name of [...this.manifests.keys()]) {
      if (!this.injected.has(name)) {
        this.manifests.delete(name);
      }
    }
    this.descriptors.clear();
    this.datasetLists.clear();
    this.unreadManifests.clear();
    this.unreadDatasetLists.clear();
  }

  /** The endpoint of the configured service `serviceName`. */
  endpointOf(serviceName: string): WowServiceEndpoint {
    const endpoint = this.services.get(serviceName);
    if (endpoint === undefined) {
      throw new Error(`No service "${serviceName}" is configured.`);
    }
    return endpoint;
  }

  /** Resolves the target service name and endpoint, or returns a structured error. */
  resolve(service?: string):
    | {
        readonly ok: true;
        readonly name: string;
        readonly endpoint: WowServiceEndpoint;
      }
    | { readonly ok: false; readonly error: WowToolErrorOutput } {
    const names = this.serviceNames;
    if (service !== undefined) {
      const endpoint = this.services.get(service);
      if (endpoint === undefined) {
        return {
          ok: false,
          error: toolError(
            'not_found',
            `Unknown service "${service}". Available services: ${names.join(', ')}.`,
            {
              details: { availableServices: [...names] },
              hints: [
                names.length > 0
                  ? `Set "service" to one of the configured services: ${names.join(', ')}.`
                  : 'No Wow services are configured; check host tool registration.',
              ],
            },
          ),
        };
      }
      return { ok: true, name: service, endpoint };
    }
    if (this.defaultService !== undefined) {
      return this.resolve(this.defaultService);
    }
    if (names.length === 1) {
      const only = names[0];
      return { ok: true, name: only, endpoint: this.endpointOf(only) };
    }
    return {
      ok: false,
      error: toolError(
        names.length === 0 ? 'not_found' : 'ambiguous',
        names.length === 0
          ? 'No Wow services are configured.'
          : `Multiple services are configured (${names.join(', ')}); specify the "service" parameter.`,
        {
          details: { availableServices: [...names] },
          hints: [
            names.length === 0
              ? 'Configure at least one service in createWowClientTools({ services }).'
              : `Specify "service" as one of: ${names.join(', ')}.`,
          ],
        },
      ),
    };
  }

  /** Builds {@link WowClientOptions} for a configured endpoint. */
  clientOptionsOf(
    endpoint: WowServiceEndpoint,
    basePathOverride?: string,
  ): WowClientOptions {
    const basePath = basePathOverride ?? endpoint.basePath;
    return {
      fetcher: endpoint.fetcher,
      ...(basePath === undefined ? {} : { basePath }),
      ...(endpoint.defaultWaitMs === undefined
        ? {}
        : { defaultWaitMs: endpoint.defaultWaitMs }),
      ...(endpoint.spaceHeader === undefined
        ? {}
        : { spaceHeader: endpoint.spaceHeader }),
    };
  }

  /** Whether a static or previously fetched Manifest is cached for `serviceName`. */
  hasManifest(serviceName: string): boolean {
    return this.manifests.has(serviceName);
  }

  /**
   * Whether runtime `GET /wow/manifest` is permitted for `serviceName` when no
   * static Manifest was injected.
   */
  canFetchManifest(serviceName: string): boolean {
    const endpoint = this.services.get(serviceName);
    return endpoint !== undefined && endpoint.allowManifestFetch !== false;
  }

  /**
   * Loads and caches the Manifest for `serviceName`, returning `undefined`
   * without issuing any network call when no static Manifest was injected and
   * `allowManifestFetch` is `false`.
   */
  async getManifestOrUndefined(
    serviceName: string,
    signal?: AbortSignal,
  ): Promise<Manifest | undefined> {
    const cached = this.manifests.get(serviceName);
    if (cached !== undefined) return cached;
    const endpoint = this.endpointOf(serviceName);
    if (endpoint.allowManifestFetch === false) {
      return undefined;
    }
    // The bound of a number may be one a double does not hold.
    const manifest = await fetchManifest(
      this.clientOptionsOf(endpoint),
      readOptions(signal),
    );
    this.manifests.set(serviceName, manifest);
    return manifest;
  }

  /** Loads and caches the full Manifest for `serviceName`. */
  async getManifest(
    serviceName: string,
    signal?: AbortSignal,
  ): Promise<Manifest> {
    const manifest = await this.getManifestOrUndefined(serviceName, signal);
    if (manifest === undefined) {
      throw new Error(
        `Runtime manifest fetch is disabled for service "${serviceName}" and no static manifest was provided.`,
      );
    }
    return manifest;
  }

  /**
   * Lists datasets for `serviceName` using ETag conditional caching when no tag
   * filter is applied, and names the services the listing misses. Such a
   * listing is not kept: the whole one read before it still is.
   */
  async listDatasets(
    serviceName: string,
    options?: { readonly tag?: string; readonly signal?: AbortSignal },
  ): Promise<DatasetList> {
    const client = new DatasetClient(
      this.clientOptionsOf(this.endpointOf(serviceName)),
    );
    if (options?.tag !== undefined) {
      return client.list({ tag: options.tag, signal: options.signal });
    }
    const cached = this.datasetLists.get(serviceName);
    const tagged = await client.listTagged(cached?.version, {
      signal: options?.signal,
    });
    if (tagged.notModified) {
      return { datasets: cached?.datasets ?? [] };
    }
    if (!tagged.list.missing?.length) {
      this.datasetLists.set(serviceName, {
        version: tagged.version,
        datasets: tagged.list.datasets,
      });
    }
    return tagged.list;
  }

  /**
   * The model `kind` / `context` / `name` as the service lists it: an
   * aggregate held to the service's Manifest (injected, cached, or fetched
   * when its fetch is allowed), a dataset to its dataset list. A cached
   * Manifest the service fetched, or a cached dataset list, is read again
   * once before a name it does not hold is refused: nothing is sent for a
   * model a list that was read does not hold.
   *
   * Where there is no list to hold the names to, they are taken as given,
   * each sent as one encoded path segment of this service's routes, and the
   * service decides: an aggregate when the host injected no Manifest and
   * turned its fetch off, or when the Manifest cannot be read; a dataset
   * when its list cannot be read. A model taken so after a failed read says
   * so ({@link ListedModel.unchecked}). A read answered 404 or 501 (the
   * endpoint is absent or unimplemented) is not tried again until
   * {@link forgetCaller}; transient failures and auth refusals (401, 403, the
   * network, a timeout, another 5xx) are tried again on the next call. A
   * cancelled read rejects.
   *
   * @throws an error {@link formatClientError} reports as `not_found` when a
   *   list that was read does not hold the model, or as `failed` when that is
   *   a dataset list which misses a service
   */
  async findModel(
    serviceName: string,
    kind: WowCatalogModelKind,
    context: string,
    name: string,
    signal?: AbortSignal,
  ): Promise<ListedModel> {
    const normalizedName = normalizeModelName(context, name);
    const given = { kind, context, name: normalizedName };
    if (kind === 'dataset') {
      const found = await this.findDataset(
        serviceName,
        context,
        normalizedName,
        signal,
      );
      return 'unchecked' in found
        ? { ...given, unchecked: found.unchecked }
        : {
            kind,
            context: found.entry.context,
            name: found.entry.dataset,
            entry: found.entry,
          };
    }
    const cached = this.manifests.get(serviceName);
    let manifest = cached;
    if (manifest === undefined && this.canFetchManifest(serviceName)) {
      const read = await this.readList(
        this.unreadManifests,
        serviceName,
        'manifest',
        () => this.getManifest(serviceName, signal),
        signal,
      );
      if ('unchecked' in read) return { ...given, unchecked: read.unchecked };
      manifest = read.list;
    }
    if (manifest === undefined) return given;
    let listed = listedAggregate(manifest, context, normalizedName);
    if (
      listed === undefined &&
      cached !== undefined &&
      !this.injected.has(serviceName) &&
      this.canFetchManifest(serviceName)
    ) {
      const again = await this.readList(
        new Map(),
        serviceName,
        'manifest',
        () => this.fetchManifestAgain(serviceName, signal),
        signal,
      );
      if ('list' in again) {
        manifest = again.list;
        listed = listedAggregate(manifest, context, normalizedName);
      }
    }
    if (listed === undefined) {
      throw buildMissingModelError(
        serviceName,
        kind,
        context,
        normalizedName,
        manifest.contexts.flatMap(item =>
          item.aggregates.map(entry => ({
            context: item.name,
            name: entry.name,
          })),
        ),
      );
    }
    return { kind, ...listed };
  }

  /**
   * Reads a service's Manifest or dataset list with `read`, or says why it
   * cannot be had: a refusal remembered in `unread`, or this read's failure,
   * remembered there when it says the list is not there or not for this
   * caller. A cancelled read rejects.
   */
  private async readList<T>(
    unread: Map<string, UncheckedLookup>,
    serviceName: string,
    source: UncheckedLookup['source'],
    read: () => Promise<T>,
    signal?: AbortSignal,
  ): Promise<{ readonly list: T } | { readonly unchecked: UncheckedLookup }> {
    const remembered = unread.get(serviceName);
    if (remembered !== undefined) return { unchecked: remembered };
    try {
      return { list: await read() };
    } catch (error) {
      if (signal?.aborted) throw error;
      const status = httpStatusOf(error);
      const unchecked: UncheckedLookup = {
        source,
        code: formatClientError(error).code,
        ...(status === undefined ? {} : { status }),
      };
      if (status !== undefined && LASTING_LOOKUP_REFUSALS.has(status)) {
        unread.set(serviceName, unchecked);
      }
      return { unchecked };
    }
  }

  /** Reads the Manifest of `serviceName` again, a fetched one gone stale. */
  private async fetchManifestAgain(
    serviceName: string,
    signal?: AbortSignal,
  ): Promise<Manifest> {
    const manifest = await fetchManifest(
      this.clientOptionsOf(this.endpointOf(serviceName)),
      { signal },
    );
    this.manifests.set(serviceName, manifest);
    return manifest;
  }

  private async findDataset(
    serviceName: string,
    context: string,
    dataset: string,
    signal?: AbortSignal,
  ): Promise<
    { readonly entry: DatasetEntry } | { readonly unchecked: UncheckedLookup }
  > {
    const named = (entry: DatasetEntry): boolean =>
      entry.context === context && entry.dataset === dataset;
    const cachedList = this.datasetLists.get(serviceName)?.datasets;
    const cached = cachedList?.find(named);
    if (cached !== undefined) return { entry: cached };
    const read = await this.readList(
      cachedList === undefined ? this.unreadDatasetLists : new Map(),
      serviceName,
      'dataset list',
      () => this.listDatasets(serviceName, { signal }),
      signal,
    );
    let listed: DatasetList;
    if ('list' in read) listed = read.list;
    else if (cachedList !== undefined) listed = { datasets: cachedList };
    else return read;
    const { datasets, missing = [] } = listed;
    const found = datasets.find(named);
    if (found === undefined) {
      if (missing.length > 0)
        throw new UnlistedDatasetError(
          serviceName,
          `${context}.${dataset}`,
          missing,
        );
      throw buildMissingModelError(
        serviceName,
        'dataset',
        context,
        dataset,
        datasets.map(entry => ({
          context: entry.context,
          name: entry.dataset,
        })),
      );
    }
    return { entry: found };
  }

  /** Creates a query model client for a model the service lists, a dataset's on its listed path. */
  queryClientOf(
    serviceName: string,
    model: ListedModel,
  ): QueryModelClient<Record<string, unknown>> {
    const clientOpts = this.clientOptionsOf(this.endpointOf(serviceName));
    const type = { context: model.context, name: model.name };
    if (model.kind === 'snapshot') {
      return new SnapshotQueryClient(
        type,
        clientOpts,
      ) as unknown as QueryModelClient<Record<string, unknown>>;
    }
    if (model.kind === 'events') {
      return new EventQueryClient(
        type,
        clientOpts,
      ) as unknown as QueryModelClient<Record<string, unknown>>;
    }
    const datasets = new DatasetClient(clientOpts);
    return model.entry === undefined
      ? datasets.dataset(model.context, model.name)
      : datasets.fromEntry(model.entry);
  }

  /**
   * Fetches and caches the {@link QueryModelDescriptor} of the model
   * `kind` / `context` / `name`, found first as the service lists it
   * ({@link findModel}), via `ETag` / `If-None-Match`.
   */
  async getDescriptor(
    serviceName: string,
    kind: WowCatalogModelKind,
    context: string,
    name: string,
    signal?: AbortSignal,
  ): Promise<QueryModelDescriptor> {
    const model = await this.findModel(
      serviceName,
      kind,
      context,
      name,
      signal,
    );
    return this.describe(serviceName, model, signal);
  }

  /** Fetches and caches the {@link QueryModelDescriptor} of a model the service lists. */
  async describe(
    serviceName: string,
    model: ListedModel,
    signal?: AbortSignal,
  ): Promise<QueryModelDescriptor> {
    const cacheKey = descriptorKey(
      serviceName,
      model.kind,
      model.context,
      model.name,
    );
    const cached = this.descriptors.get(cacheKey);
    const client = this.queryClientOf(serviceName, model);
    const result = await client.describe(cached?.version, { signal });
    if (result.notModified) {
      if (cached !== undefined) return cached.descriptor;
      throw new Error(
        'Descriptor endpoint returned 304 without If-None-Match.',
      );
    }
    this.descriptors.set(cacheKey, {
      version: result.version ?? result.descriptor.version,
      descriptor: result.descriptor,
    });
    return result.descriptor;
  }

  /** Returns a cached descriptor without issuing a network request. */
  peekDescriptor(
    serviceName: string,
    kind: WowCatalogModelKind,
    context: string,
    name: string,
  ): QueryModelDescriptor | undefined {
    const normalizedName = normalizeModelName(context, name);
    return this.descriptors.get(
      descriptorKey(serviceName, kind, context, normalizedName),
    )?.descriptor;
  }

  /**
   * Finds a command in a Manifest by full name, alias, or short name, detecting
   * multi-aggregate ambiguity unless disambiguated by `targetAggregate`.
   */
  findCommand(
    serviceName: string,
    manifest: Manifest,
    commandName: string,
    targetAggregate?: { readonly context: string; readonly name: string },
  ): FindCommandResult {
    return findManifestCommand(
      serviceName,
      manifest,
      commandName,
      targetAggregate,
    );
  }

  /** Finds a custom service route in a Manifest by context and route name. */
  findRoute(
    serviceName: string,
    manifest: Manifest,
    contextName: string,
    routeName: string,
  ): ResolvedManifestRoute | undefined {
    return findManifestRoute(serviceName, manifest, contextName, routeName);
  }
}
