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

import { type ViewInstance, type ViewPreferences } from '../model/index.js';
import { builtinFieldKindRegistry, issue } from '../filter/index.js';
import type { ReadOptions, ViewPermissions } from '../store/ViewStore.js';
import { defaultRuntimeEnvironment } from './environment.js';
import { RequestRunner } from './requestRunner.js';
import { engineLabels } from './referenceLabels.js';
import type { ViewEngineOptions, ViewListing } from './viewEngineOptions.js';
import type { SaveAsInput, ViewRuntime } from './viewRuntimeTypes.js';
import { InstanceWrites } from './instanceWrites.js';
import { PanelViews } from './panelViews.js';
import type { WritePayload } from './write.js';
import { WriteLedger } from './writeLedger.js';
import { ViewChanges } from './viewChanges.js';
import { systemInstances } from './definitions.js';
import { PermissionGuard } from './permissions.js';
import { PreferenceCache, PreferenceCommands } from './preferences.js';
import { OpenRuntimes } from './openRuntimes.js';
import { storedSummaries, SummaryCache, toListedSummary } from './summaries.js';
import { TabMemory } from './tabMemory.js';
import { RuntimeFactory } from './runtimeFactory.js';
import { SourceCapabilities } from './capabilities.js';
import { readsInForce } from './definitionInForce.js';
import { Lifetime, readFor } from './lifetime.js';
import { Resources } from './resources.js';
import { reportingStore } from './failure/failures.js';
import {
  requireSupportedConfig,
  requireTitle,
  savableState,
  storable,
} from './commandChecks.js';
import { readReferences } from './publish.js';
import { ViewOpening } from './viewOpening.js';

/** Assembles the internal collaborators owned by a `ViewEngine`. */
export function assembleEngine(
  options: ViewEngineOptions,
  readPreferences: (definitionId: string) => Promise<ViewPreferences>,
) {
  const environment = options.environment ?? defaultRuntimeEnvironment();
  const store = reportingStore(options.store, environment);
  const kinds = options.kinds ?? builtinFieldKindRegistry;
  const runtimes = new OpenRuntimes();
  const summaries = new SummaryCache();
  const refs: { resources?: Resources; opening?: ViewOpening } = {};
  // Whose opens, exports and records read are on their way.
  const caller = new Lifetime();

  const capabilities = new SourceCapabilities({
    kinds,
    limits: options.limits,
    environment,
    resolveSource: key => refs.resources!.resolveSource(key),
    declared: id => refs.resources!.registry.definitions.get(id),
    report: found => refs.resources!.report(found),
  });
  const limits = capabilities.fallback;
  const runner = new RequestRunner(limits);
  const resources = new Resources(options, kinds, limits, source =>
    capabilities.dropSource(source),
  );
  refs.resources = resources;
  const registry = resources.registry;
  readsInForce(registry.definitions, capabilities);
  const changes = new ViewChanges(found => resources.report(found));
  const labels = engineLabels({
    optionSource: key => resources.optionSource(key),
    limits,
    environment,
  });
  const guard = new PermissionGuard(store);
  const preferenceCache = new PreferenceCache(store);
  const ledger = new WriteLedger({
    store,
    newRequestId: options.newRequestId,
    noteInstance: (...told) => summaries.note(...told),
    knownRevision: id => summaries.knownRevision(id),
    dropInstance: (id, definitionId, owner) => {
      summaries.drop(id, definitionId);
      for (const holder of runtimes.holders(id, owner)) runtimes.forget(holder);
    },
    notePreferences: (definitionId, preferences) =>
      preferenceCache.note(definitionId, preferences),
    readPreferences,
    holders: id => runtimes.holders(id),
    referenceOf: readReferences(summaries, store, registry),
    noteChange: change => changes.emit(change),
  });
  const goneViewIds = (definitionId: string) => summaries.gone(definitionId);
  const noteSeen = (definitionId: string, id: string) =>
    summaries.noteSeen(definitionId, id);
  const preferenceCommands = new PreferenceCommands({
    cache: preferenceCache,
    guard,
    permissions: (definitionId): ViewPermissions => guard.of(definitionId),
    goneViewIds,
    begin: () => {
      const dispatch = ledger.begin();
      return Object.assign(
        (payload: WritePayload) => dispatch(payload, undefined),
        { stillCalling: dispatch.stillCalling },
      );
    },
  });
  const tabs = new TabMemory({
    current: definitionId => preferenceCache.current(definitionId),
    goneViewIds,
    noteSeen,
    update: (definitionId, change) =>
      preferenceCommands.quietly(definitionId, change),
    abandon: handle => {
      if (ledger.pendingWrites().has(handle.id)) ledger.abandonWrite(handle);
    },
  });
  const writes = new InstanceWrites({
    store,
    guard,
    definition: id => registry.require(id),
    prune: () => runtimes.prune(),
    holders: id => runtimes.holders(id),
    listed: id => summaries.get(id),
    readInstance: id => refs.opening!.readInstance(id),
    declared: id => {
      const def = resources.definitions.get(id);
      return def ? systemInstances(def) : [];
    },
    maxDashboardPanels: limits.maxDashboardPanels,
    ledger,
  });
  const panelViews = new PanelViews({ registry, kinds, limits, guard, ledger });
  const factory = new RuntimeFactory({
    definitions: registry,
    kinds,
    limits,
    environment,
    runner,
    resolveSource: key => resources.resolveSource(key),
    labels,
    readInstance: id => refs.opening!.readInstance(id),
    capabilities,
    report: found => resources.report(found),
    caller,
  });
  const opening = new ViewOpening({
    store,
    caller,
    registry,
    capabilities,
    tabs,
    runtimes,
    factory,
    noteSeen,
  });
  refs.opening = opening;

  return {
    store,
    environment,
    kinds,
    limits,
    runner,
    capabilities,
    resources,
    registry,
    guard,
    preferenceCache,
    preferenceCommands,
    runtimes,
    caller,
    opening,
    ledger,
    panelViews,
    writes,
    changes,
    summaries,
    labels,
    tabs,
  };
}

export type EngineInternals = ReturnType<typeof assembleEngine>;

/** Lists code-declared system views first, then stored views for `definitionId`. */
export async function listEngineViews(
  internals: EngineInternals,
  definitionId: string,
  options: ReadOptions,
): Promise<ViewListing> {
  const definition = internals.registry.require(definitionId);
  const declared = systemInstances(definition).map(toListedSummary);
  const listing = await internals.summaries.listing(
    definitionId,
    declared,
    () =>
      storedSummaries(
        internals.store,
        definitionId,
        id =>
          internals.resources.report(
            issue('view.list.reserved-id', [], { id }),
            definitionId,
          ),
        {
          limit: internals.limits.maxListedViews,
          ...(options.signal === undefined ? {} : { signal: options.signal }),
        },
      ),
  );
  if (listing.freshness !== undefined && !options.signal?.aborted)
    options.onFreshness?.(listing.freshness);
  return listing;
}

/** First save creates, later saves overwrite; both require a clean draft. */
export async function saveEngineRuntime(
  internals: EngineInternals,
  runtime: ViewRuntime,
): Promise<ViewInstance> {
  const target = internals.runtimes.require(runtime);
  const currentSaved = target.getSnapshot().saved;
  if (currentSaved) requireSupportedConfig(currentSaved.config);
  const dispatch = internals.ledger.begin();
  const { stillCalling } = dispatch;
  const state = await readFor(stillCalling, savableState(target, stillCalling));
  if (!state.saved) {
    const input = {
      definitionId: target.definition.id,
      title: requireTitle(state.title),
      scope: state.scope,
      config: storable(target, state.draft),
    };
    internals.guard.requireCreate(target.definition.id, state.scope);
    return (await dispatch(
      { action: 'create', input, intent: 'first-save' },
      target,
    )) as ViewInstance;
  }
  const saved = state.saved;
  requireSupportedConfig(saved.config);
  internals.guard.requireInstance(saved, 'save');
  const payload: WritePayload = {
    action: 'save',
    id: saved.id,
    revision: saved.revision,
    config: storable(target, state.draft),
  };
  return (await dispatch(payload, target, {
    scope: saved.scope,
  })) as ViewInstance;
}

/** Saves a copy of an open runtime under a new title and scope. */
export async function saveEngineRuntimeAs(
  internals: EngineInternals,
  runtime: ViewRuntime,
  input: SaveAsInput,
): Promise<ViewInstance> {
  const target = internals.runtimes.require(runtime);
  const dispatch = internals.ledger.begin();
  const { stillCalling } = dispatch;
  const state = await readFor(
    stillCalling,
    savableState(target, stillCalling, input.scope),
  );
  const title = requireTitle(input.title);
  internals.guard.requireCreate(target.definition.id, input.scope);
  return (await dispatch(
    {
      action: 'create',
      input: {
        definitionId: target.definition.id,
        title,
        scope: input.scope,
        config: storable(target, state.draft),
      },
      intent: 'save-as',
    },
    target,
  )) as ViewInstance;
}
