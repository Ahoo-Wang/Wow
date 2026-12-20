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

import { DatasetActionsClient, type Manifest } from '@ahoo-wang/wow-client';
import type {
  WowCatalogListInput,
  WowCatalogProvider,
  WowCatalogScope,
} from '@ahoo-wang/wow-client/dsl';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
  toToolJsonValue,
} from '../core/budget.js';
import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import {
  describeCatalogCommand,
  describeCatalogModel,
  listCatalogRoutes,
} from './catalogDescribe.js';
import {
  clampLimit,
  commandAccessSubject,
  matchesKeyword,
  resolveCatalogServices,
} from './catalogHelpers.js';
import { formatClientError } from './registryErrors.js';
import {
  buildDegradedItem,
  classifyCommand,
  isAccessAllowed,
  isCommandAllowed,
  isRouteAllowed,
  type ServiceRegistry,
} from './serviceRegistry.js';
import type {
  WowCatalogDegradedItem,
  WowCatalogProviderOptions,
} from './types.js';

export { createCatalogDiscoverTool } from './catalogDiscoverTool.js';

/**
 * Internal builder creating a {@link WowCatalogProvider} backed by an existing
 * {@link ServiceRegistry}.
 */
export function buildWowCatalogProvider(
  registry: ServiceRegistry,
  options: WowCatalogProviderOptions,
): WowCatalogProvider {
  const maxBytes = options.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;
  const descCtx = { registry, options, maxBytes };

  return {
    async listCatalog(input: WowCatalogListInput): Promise<ToolJsonObject> {
      const scope: WowCatalogScope = input.scope ?? 'all';
      const limit = clampLimit(input.limit);
      const resolved = resolveCatalogServices(registry, input.service);
      if (!resolved.ok) return resolved.error;

      const wantManifest = scope !== 'datasets';
      const wantDatasets = scope === 'all' || scope === 'datasets';
      const contexts: ToolJsonObject[] = [];
      const aggregates: ToolJsonObject[] = [];
      const commands: ToolJsonObject[] = [];
      const datasets: ToolJsonObject[] = [];
      const routes: ToolJsonObject[] = [];
      const degraded: WowCatalogDegradedItem[] = [];
      const warnings: string[] = [];

      for (const serviceName of resolved.names) {
        if (wantManifest) {
          let manifest: Manifest | undefined;
          if (
            !registry.hasManifest(serviceName) &&
            !registry.canFetchManifest(serviceName)
          ) {
            degraded.push({
              service: serviceName,
              source: 'manifest',
              reason: 'manifest_fetch_disabled',
              message: `Runtime manifest fetch is disabled for service "${serviceName}" and no static manifest was provided.`,
            });
          } else {
            try {
              manifest = await registry.getManifest(serviceName, input.signal);
            } catch (error) {
              if (input.signal?.aborted) {
                return toToolJsonValue(
                  formatClientError(error, input.signal),
                ) as ToolJsonObject;
              }
              const item = buildDegradedItem(serviceName, 'manifest', error);
              degraded.push(item);
              warnings.push(`${serviceName} manifest: ${item.message}`);
            }
          }

          if (manifest) {
            for (const ctx of manifest.contexts) {
              if (input.context && ctx.name !== input.context) continue;

              const accessibleAggregates = ctx.aggregates.filter(agg =>
                isAccessAllowed(options.canAccess, {
                  kind: 'aggregate',
                  service: serviceName,
                  context: ctx.name,
                  aggregate: agg.name,
                  name: agg.name,
                  id: `${ctx.name}.${agg.name}`,
                }),
              );
              const accessibleRoutes = (ctx.routes ?? []).filter(route =>
                isAccessAllowed(options.canAccess, {
                  kind: 'route',
                  service: serviceName,
                  context: ctx.name,
                  name: route.name,
                  id: `${ctx.name}:${route.name}`,
                  method: route.route.method,
                }),
              );

              let accessibleCommandCount = 0;
              for (const agg of ctx.aggregates) {
                for (const cmd of agg.commands) {
                  if (cmd.internal === true) continue;
                  const fullName = cmd.system
                    ? cmd.name
                    : `${ctx.name}.${agg.name}.${cmd.name}`;
                  if (
                    !isAccessAllowed(
                      options.canAccess,
                      commandAccessSubject(
                        serviceName,
                        ctx.name,
                        fullName,
                        agg.name,
                      ),
                    )
                  ) {
                    continue;
                  }
                  accessibleCommandCount += 1;
                  if (
                    (scope === 'all' || scope === 'commands') &&
                    matchesKeyword(input.keyword, fullName, cmd.description)
                  ) {
                    const { safetyClass } = classifyCommand(fullName, cmd);
                    commands.push(
                      toToolJsonValue({
                        service: serviceName,
                        context: ctx.name,
                        aggregate: agg.name,
                        command: fullName,
                        description: cmd.description,
                        creation: cmd.creation,
                        idProperty: cmd.idProperty,
                        idSource: agg.idSource ?? 'assigned',
                        safetyClass,
                        allowed: isCommandAllowed(
                          fullName,
                          cmd,
                          options.commandPolicy,
                        ),
                      }) as ToolJsonObject,
                    );
                  }
                }
              }

              for (const cmd of ctx.commands ?? []) {
                if (cmd.internal === true) continue;
                const fullName = cmd.name;
                if (
                  !isAccessAllowed(
                    options.canAccess,
                    commandAccessSubject(serviceName, ctx.name, fullName),
                  )
                ) {
                  continue;
                }
                accessibleCommandCount += 1;
                if (
                  (scope === 'all' || scope === 'commands') &&
                  matchesKeyword(input.keyword, fullName, cmd.description)
                ) {
                  const { safetyClass } = classifyCommand(fullName, cmd);
                  commands.push(
                    toToolJsonValue({
                      service: serviceName,
                      context: ctx.name,
                      command: fullName,
                      description: cmd.description,
                      creation: cmd.creation,
                      idProperty: cmd.idProperty,
                      safetyClass,
                      allowed: isCommandAllowed(
                        fullName,
                        cmd,
                        options.commandPolicy,
                      ),
                    }) as ToolJsonObject,
                  );
                }
              }

              const hadAnyResources =
                ctx.aggregates.length > 0 ||
                (ctx.commands?.length ?? 0) > 0 ||
                (ctx.routes?.length ?? 0) > 0;
              const contextVisible =
                options.canAccess === undefined ||
                !hadAnyResources ||
                accessibleAggregates.length > 0 ||
                accessibleCommandCount > 0 ||
                accessibleRoutes.length > 0;

              if (
                contextVisible &&
                (scope === 'all' || scope === 'contexts') &&
                matchesKeyword(input.keyword, ctx.name, ctx.description)
              ) {
                contexts.push(
                  toToolJsonValue({
                    service: serviceName,
                    name: ctx.name,
                    description: ctx.description,
                    aggregateCount: accessibleAggregates.length,
                    routeCount: accessibleRoutes.length,
                  }) as ToolJsonObject,
                );
              }

              if (scope === 'all' || scope === 'aggregates') {
                for (const agg of accessibleAggregates) {
                  if (
                    matchesKeyword(
                      input.keyword,
                      ctx.name,
                      agg.name,
                      agg.description,
                    )
                  ) {
                    aggregates.push(
                      toToolJsonValue({
                        service: serviceName,
                        context: ctx.name,
                        name: agg.name,
                        description: agg.description,
                        snapshotEnabled: agg.snapshot.enabled,
                        idSource: agg.idSource ?? 'assigned',
                        ownership: agg.ownership ?? 'owner',
                        queryModels: agg.queries.map(q => q.model),
                      }) as ToolJsonObject,
                    );
                  }
                }
              }

              if (scope === 'all' || scope === 'routes') {
                for (const route of accessibleRoutes) {
                  if (
                    !matchesKeyword(
                      input.keyword,
                      ctx.name,
                      route.name,
                      route.route.path,
                      route.description,
                    )
                  ) {
                    continue;
                  }
                  routes.push(
                    toToolJsonValue({
                      service: serviceName,
                      context: ctx.name,
                      name: route.name,
                      method: route.route.method,
                      path: route.route.path,
                      description: route.description,
                      deprecated: route.deprecated === true,
                      allowed: isRouteAllowed(
                        ctx.name,
                        route,
                        options.routePolicy,
                      ),
                    }) as ToolJsonObject,
                  );
                }
              }
            }
          }
        }

        if (wantDatasets) {
          try {
            const entries = await registry.listDatasets(serviceName, {
              tag: input.tag,
              signal: input.signal,
            });
            const actionsClient = options.includeDatasetActions
              ? new DatasetActionsClient(
                  registry.clientOptionsOf(registry.endpointOf(serviceName)),
                )
              : undefined;
            for (const entry of entries) {
              if (input.context && entry.context !== input.context) continue;
              if (
                !isAccessAllowed(options.canAccess, {
                  kind: 'dataset',
                  service: serviceName,
                  context: entry.context,
                  name: entry.dataset,
                  id: entry.name,
                })
              ) {
                continue;
              }
              if (
                !matchesKeyword(
                  input.keyword,
                  entry.name,
                  entry.title,
                  entry.description,
                  entry.tags,
                )
              ) {
                continue;
              }
              let referenceActions: ToolJsonValue | undefined;
              if (actionsClient && entry.actionsPath) {
                try {
                  const res = await actionsClient.list(entry, undefined, {
                    signal: input.signal,
                  });
                  if (!res.notModified) {
                    referenceActions = toToolJsonValue(
                      res.actions.fields.map(field => ({
                        field: field.field,
                        context: field.context,
                        aggregate: field.aggregate,
                        statePreview: field.statePreview === true,
                        commands: field.commands.map(c => c.name),
                      })),
                    );
                  }
                } catch (err) {
                  if (input.signal?.aborted) {
                    throw err;
                  }
                  const item = buildDegradedItem(
                    serviceName,
                    'dataset_actions',
                    err,
                    entry.name,
                  );
                  degraded.push(item);
                  warnings.push(
                    `${serviceName} dataset actions (${entry.name}): ${item.message}`,
                  );
                }
              }
              datasets.push(
                toToolJsonValue({
                  service: serviceName,
                  name: entry.name,
                  context: entry.context,
                  dataset: entry.dataset,
                  title: entry.title,
                  description: entry.description,
                  tags: entry.tags ?? [],
                  hasActions: Boolean(entry.actionsPath),
                  ...(referenceActions === undefined
                    ? {}
                    : { referenceActions }),
                }) as ToolJsonObject,
              );
            }
          } catch (error) {
            if (input.signal?.aborted) {
              return toToolJsonValue(
                formatClientError(error, input.signal),
              ) as ToolJsonObject;
            }
            const item = buildDegradedItem(serviceName, 'datasets', error);
            degraded.push(item);
            warnings.push(`${serviceName} datasets: ${item.message}`);
          }
        }
      }

      const sections: Record<string, readonly ToolJsonObject[]> = {};
      if (scope === 'all' || scope === 'contexts') {
        sections.contexts = contexts.slice(0, limit);
      }
      if (scope === 'all' || scope === 'aggregates') {
        sections.aggregates = aggregates.slice(0, limit);
      }
      if (scope === 'all' || scope === 'commands') {
        sections.commands = commands.slice(0, limit);
      }
      if (scope === 'all' || scope === 'datasets') {
        sections.datasets = datasets.slice(0, limit);
      }
      if (scope === 'all' || scope === 'routes') {
        sections.routes = routes.slice(0, limit);
      }

      const buildPayload = (
        trimmed: Record<string, readonly ToolJsonObject[]>,
        outputTruncated: boolean,
      ): ToolJsonObject => {
        const effectiveWarnings = outputTruncated
          ? [
              ...warnings,
              'Catalog output was truncated to fit the response byte budget. Narrow the query with scope, context, keyword, tag, or a smaller limit.',
            ]
          : warnings;
        return {
          ok: true,
          scope,
          ...trimmed,
          ...(degraded.length > 0
            ? { degraded: toToolJsonValue(degraded) }
            : {}),
          ...(effectiveWarnings.length > 0
            ? { warnings: effectiveWarnings }
            : {}),
          outputTruncated,
        };
      };

      const full = buildPayload(sections, false);
      if (jsonByteLength(full) <= maxBytes) {
        return full;
      }

      // Shrink largest sections proportionally until within soft byte budget.
      const mutable: Record<string, ToolJsonObject[]> = Object.fromEntries(
        Object.entries(sections).map(([k, v]) => [k, [...v]]),
      );
      while (jsonByteLength(buildPayload(mutable, true)) > maxBytes) {
        const largest = Object.entries(mutable).reduce<
          [string, ToolJsonObject[]] | undefined
        >(
          (best, cur) => (cur[1].length > (best?.[1].length ?? 0) ? cur : best),
          undefined,
        );
        if (!largest || largest[1].length === 0) break;
        largest[1].splice(Math.floor(largest[1].length / 2));
      }
      return buildPayload(mutable, true);
    },
    describeModel(input) {
      return describeCatalogModel(descCtx, input);
    },

    describeCommand(input) {
      return describeCatalogCommand(descCtx, input);
    },

    listRoutes(input) {
      return listCatalogRoutes(descCtx, input);
    },
  };
}
