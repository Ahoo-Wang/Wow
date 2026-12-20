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

import { DatasetActionsClient } from '@ahoo-wang/wow-client';
import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowCatalogDescribeCommandInput,
  WowCatalogDescribeModelInput,
  WowCatalogListInput,
  WowCatalogListRoutesInput,
  WowCatalogProvider,
  WowCatalogScope,
  WowTool,
} from '../core/contract.js';
import type { Manifest } from '@ahoo-wang/wow-client';
import {
  DEFAULT_MAX_OUTPUT_BYTES,
  jsonByteLength,
  toToolJsonValue,
  truncateListToBudget,
  truncateTextToBudget,
} from '../core/budget.js';
import {
  isArrayField,
  isPlainObject,
  parseModelTarget,
} from './descriptorValidation.js';
import {
  enrichClientError,
  formatBoundedList,
  suggestClosestNames,
} from './errorHints.js';
import {
  buildDegradedItem,
  classifyCommand,
  formatClientError,
  type ListedModel,
  isAccessAllowed,
  isCommandAllowed,
  isDegradableCatalogError,
  isRouteAllowed,
  modelAccessSubject,
  rejectForbiddenArgs,
  type ResolvedManifestCommand,
  resolveManifestSchema,
  type ServiceRegistry,
  summarizeDescriptor,
  toolError,
  withUncheckedWarning,
} from './serviceRegistry.js';
import type {
  WowCatalogAccessSubject,
  WowCatalogDegradedItem,
  WowCatalogProviderOptions,
} from './types.js';

function commandAccessSubject(
  service: string,
  context: string,
  fullName: string,
  aggregate?: string,
): WowCatalogAccessSubject {
  return {
    kind: 'command',
    service,
    context,
    ...(aggregate === undefined ? {} : { aggregate }),
    name: fullName,
    id: fullName,
  };
}

const VALID_CATALOG_SCOPES: ReadonlySet<string> = new Set<WowCatalogScope>([
  'contexts',
  'aggregates',
  'commands',
  'datasets',
  'routes',
  'all',
]);

const DEFAULT_LIST_LIMIT = 30;
const MAX_LIST_LIMIT = 100;

function matchesKeyword(
  keyword: string | undefined,
  ...parts: (string | readonly string[] | null | undefined)[]
): boolean {
  if (!keyword) return true;
  const needle = keyword.toLowerCase();
  for (const part of parts) {
    if (typeof part === 'string' && part.toLowerCase().includes(needle)) {
      return true;
    }
    if (
      Array.isArray(part) &&
      part.some(item => item.toLowerCase().includes(needle))
    ) {
      return true;
    }
  }
  return false;
}

function clampLimit(limit: number | undefined): number {
  if (typeof limit !== 'number' || !Number.isFinite(limit)) {
    return DEFAULT_LIST_LIMIT;
  }
  return Math.max(1, Math.min(MAX_LIST_LIMIT, Math.trunc(limit)));
}

function exactNumberPathsFromSchema(
  schema: ToolJsonValue,
  prefix = '',
  seen: Set<string> = new Set(),
): string[] {
  if (schema === null || typeof schema !== 'object' || Array.isArray(schema)) {
    return [];
  }
  const obj = schema as ToolJsonObject;
  const out: string[] = [];
  const format = obj.format;
  if (
    prefix !== '' &&
    typeof format === 'string' &&
    (format === 'int64' || format === 'bigint' || format === 'decimal') &&
    !seen.has(prefix)
  ) {
    seen.add(prefix);
    out.push(prefix);
  }
  const props = obj.properties;
  if (props !== null && typeof props === 'object' && !Array.isArray(props)) {
    for (const [key, propSchema] of Object.entries(props)) {
      const next = prefix === '' ? key : `${prefix}.${key}`;
      out.push(...exactNumberPathsFromSchema(propSchema, next, seen));
    }
  }
  if (obj.items !== undefined) {
    const itemPrefix = prefix === '' ? '[]' : `${prefix}[]`;
    if (Array.isArray(obj.items)) {
      for (const itemSchema of obj.items) {
        out.push(...exactNumberPathsFromSchema(itemSchema, itemPrefix, seen));
      }
    } else {
      out.push(...exactNumberPathsFromSchema(obj.items, itemPrefix, seen));
    }
  }
  for (const unionKey of ['oneOf', 'anyOf', 'allOf'] as const) {
    const branches = obj[unionKey];
    if (Array.isArray(branches)) {
      for (const branch of branches) {
        out.push(...exactNumberPathsFromSchema(branch, prefix, seen));
      }
    }
  }
  return out;
}

function fitCommandSchemaPayload(
  base: ToolJsonObject,
  resolvedSchema: ToolJsonValue,
  maxBytes: number,
): ToolJsonObject {
  const full: ToolJsonObject = {
    ...base,
    schema: resolvedSchema,
    outputTruncated: false,
  };
  if (jsonByteLength(full) <= maxBytes) {
    return full;
  }
  const baseBytes = jsonByteLength({
    ...base,
    schema: '',
    warnings: [
      'Command JSON Schema was truncated to fit the output byte budget.',
    ],
    outputTruncated: true,
  });
  const schemaBudget = Math.max(128, maxBytes - baseBytes);
  return {
    ...base,
    schema: truncateTextToBudget(JSON.stringify(resolvedSchema), schemaBudget),
    warnings: [
      'Command JSON Schema was truncated to fit the output byte budget.',
    ],
    outputTruncated: true,
  };
}

/**
 * Internal builder creating a {@link WowCatalogProvider} backed by an existing
 * {@link ServiceRegistry}.
 */
export function buildWowCatalogProvider(
  registry: ServiceRegistry,
  options: WowCatalogProviderOptions,
): WowCatalogProvider {
  const maxBytes = options.maxOutputBytes ?? DEFAULT_MAX_OUTPUT_BYTES;

  const targetServices = (
    service?: string,
  ):
    | { readonly ok: true; readonly names: readonly string[] }
    | { readonly ok: false; readonly error: ToolJsonObject } => {
    if (service !== undefined) {
      const resolved = registry.resolve(service);
      if (!resolved.ok) {
        return {
          ok: false,
          error: toToolJsonValue(resolved.error) as ToolJsonObject,
        };
      }
      return { ok: true, names: [resolved.name] };
    }
    return { ok: true, names: registry.serviceNames };
  };

  return {
    async listCatalog(input: WowCatalogListInput): Promise<ToolJsonObject> {
      const scope: WowCatalogScope = input.scope ?? 'all';
      const limit = clampLimit(input.limit);
      const resolved = targetServices(input.service);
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

    async describeModel(
      input: WowCatalogDescribeModelInput,
    ): Promise<ToolJsonObject> {
      const resolved = registry.resolve(input.service);
      if (!resolved.ok) {
        return toToolJsonValue(resolved.error) as ToolJsonObject;
      }
      const subject = modelAccessSubject(resolved.name, {
        kind: input.kind,
        context: input.context,
        name: input.name,
      });
      if (!isAccessAllowed(options.canAccess, subject)) {
        return toToolJsonValue(
          toolError(
            'forbidden',
            `Access denied to ${input.kind} model "${input.context}.${input.name}" in service "${resolved.name}".`,
            {
              hints: [
                'Caller lacks permission for this model. Do not retry; choose an authorized target from catalog_discover(action: "list").',
              ],
            },
          ),
        ) as ToolJsonObject;
      }
      let listed: Pick<ListedModel, 'unchecked'> = {};
      try {
        const model = await registry.findModel(
          resolved.name,
          input.kind,
          input.context,
          input.name,
          input.signal,
        );
        listed = model;
        const descriptor = await registry.describe(
          resolved.name,
          model,
          input.signal,
        );
        const summary = summarizeDescriptor(descriptor);
        const trimmedKeyword =
          typeof input.keyword === 'string' ? input.keyword.trim() : '';
        const keyword = trimmedKeyword === '' ? undefined : trimmedKeyword;
        const totalFieldCount = descriptor.fields.length;
        const matchedFields = keyword
          ? descriptor.fields.filter(field =>
              matchesKeyword(
                keyword,
                field.path,
                field.aliases,
                field.title,
                field.description,
                field.types,
                field.kind,
                field.semantic?.type,
              ),
            )
          : descriptor.fields;
        const elementPaths = new Set(descriptor.elements.map(e => e.path));
        const fields = matchedFields.map(field => {
          const isArray = isArrayField(field, elementPaths);
          return toToolJsonValue({
            path: field.path,
            types: field.types,
            kind: field.kind,
            ...(isArray ? { array: true } : {}),
            nullable: field.nullable,
            title: field.title,
            description: field.description,
            semantic: field.semantic,
            enum: field.enum,
            ...(field.project === false ? { projectable: false } : {}),
            filterOperators: field.filter.operators,
            sort: field.sort,
            aggregate: field.aggregate,
            scope: field.scope,
            exactNumber: field.exactNumber,
            sensitivity: field.sensitivity,
            deprecated: field.deprecated,
            aliases: field.aliases,
          }) as ToolJsonObject;
        });

        const { payload } = truncateListToBudget(
          fields,
          (sliced, outputTruncated) => ({
            ok: true,
            service: resolved.name,
            target: {
              kind: input.kind,
              context: input.context,
              name: input.name,
            },
            descriptor: summary,
            totalFieldCount,
            ...(keyword !== undefined
              ? {
                  filteredByKeyword: keyword,
                  matchedFieldCount: fields.length,
                }
              : {}),
            fields: sliced,
            ...(outputTruncated
              ? {
                  warnings: [
                    keyword !== undefined
                      ? `Descriptor field list was truncated (${sliced.length} of ${fields.length} matching fields shown, ${totalFieldCount} total) to fit the output byte budget. Narrow keyword to inspect fewer fields.`
                      : `Descriptor field list was truncated (${sliced.length} of ${totalFieldCount} fields shown) to fit the output byte budget. Pass keyword (e.g. keyword: "items") to filter fields by path, title, description, or type.`,
                  ],
                }
              : {}),
            outputTruncated,
          }),
          maxBytes,
        );
        return withUncheckedWarning(payload, model);
      } catch (error) {
        if (input.signal?.aborted) {
          return toToolJsonValue(
            formatClientError(error, input.signal),
          ) as ToolJsonObject;
        }
        const formatted = enrichClientError(
          formatClientError(error, input.signal),
        );
        if (isDegradableCatalogError(error)) {
          const degradedItem = buildDegradedItem(
            resolved.name,
            'model_descriptor',
            error,
            `${input.kind}:${input.context}.${input.name}`,
          );
          return withUncheckedWarning(
            toToolJsonValue({
              ...formatted,
              degraded: [degradedItem],
            }) as ToolJsonObject,
            listed,
          );
        }
        return withUncheckedWarning(
          toToolJsonValue(formatted) as ToolJsonObject,
          listed,
        );
      }
    },

    async describeCommand(
      input: WowCatalogDescribeCommandInput,
    ): Promise<ToolJsonObject> {
      const resolved = registry.resolve(input.service);
      if (!resolved.ok) {
        return toToolJsonValue(resolved.error) as ToolJsonObject;
      }
      if (
        !registry.hasManifest(resolved.name) &&
        !registry.canFetchManifest(resolved.name)
      ) {
        const message = `Runtime manifest fetch is disabled for service "${resolved.name}" and no static manifest was provided.`;
        const degradedItem: WowCatalogDegradedItem = {
          service: resolved.name,
          source: 'manifest',
          reason: 'manifest_fetch_disabled',
          target: input.command,
          message,
        };
        return toToolJsonValue({
          ...toolError('disabled', message, {
            hints: [
              'Runtime manifest fetch is disabled and no static manifest is configured for this service; do not retry command_schema on it.',
            ],
          }),
          degraded: [degradedItem],
        }) as ToolJsonObject;
      }
      try {
        const manifest = await registry.getManifest(
          resolved.name,
          input.signal,
        );
        const lookup = registry.findCommand(
          resolved.name,
          manifest,
          input.command,
        );
        let found: ResolvedManifestCommand;
        if (lookup.status === 'ambiguous') {
          const visible = lookup.matches.filter(
            m =>
              m.command.internal !== true &&
              isAccessAllowed(
                options.canAccess,
                commandAccessSubject(
                  resolved.name,
                  m.context.name,
                  m.fullName,
                  m.aggregate?.name,
                ),
              ),
          );
          if (visible.length === 0) {
            return toToolJsonValue(
              toolError(
                'forbidden',
                `Access denied to command "${input.command}" in service "${resolved.name}".`,
                {
                  hints: [
                    'Caller lacks permission for this command. Do not retry; pick an authorized command from catalog_discover(action: "list", scope: "commands").',
                  ],
                },
              ),
            ) as ToolJsonObject;
          }
          if (visible.length > 1) {
            const candidates = visible.map(m =>
              m.aggregate
                ? `${m.context.name}.${m.aggregate.name} (${m.fullName})`
                : `${m.context.name} (${m.fullName})`,
            );
            return toToolJsonValue(
              toolError(
                'ambiguous',
                `Command "${input.command}" matches multiple targets (${candidates.join(', ')}). Specify the full command name.`,
                {
                  details: { candidates },
                  hints: [
                    `Pass one of the exact full command names: ${formatBoundedList(candidates)}.`,
                  ],
                },
              ),
            ) as ToolJsonObject;
          }
          found = visible[0];
        } else if (
          lookup.status === 'not_found' ||
          lookup.match.command.internal === true
        ) {
          const visibleNames: string[] = [];
          for (const ctx of manifest.contexts) {
            for (const agg of ctx.aggregates) {
              for (const cmd of agg.commands) {
                if (cmd.internal === true) continue;
                const fullName = cmd.system
                  ? cmd.name
                  : `${ctx.name}.${agg.name}.${cmd.name}`;
                if (
                  isAccessAllowed(
                    options.canAccess,
                    commandAccessSubject(
                      resolved.name,
                      ctx.name,
                      fullName,
                      agg.name,
                    ),
                  )
                ) {
                  visibleNames.push(fullName);
                }
              }
            }
            for (const cmd of ctx.commands ?? []) {
              if (cmd.internal === true) continue;
              if (
                isAccessAllowed(
                  options.canAccess,
                  commandAccessSubject(resolved.name, ctx.name, cmd.name),
                )
              ) {
                visibleNames.push(cmd.name);
              }
            }
          }
          const suggestions = suggestClosestNames(input.command, visibleNames);
          return toToolJsonValue(
            toolError(
              'not_found',
              `Command "${input.command}" was not found in service "${resolved.name}".`,
              {
                ...(suggestions.length > 0
                  ? { details: { availableCommands: [...suggestions] } }
                  : {}),
                hints: [
                  suggestions.length > 0
                    ? `Call catalog_discover(action: "list", scope: "commands") to get exact command names. Closest/sample commands: ${suggestions.join(', ')}.`
                    : 'Call catalog_discover(action: "list", scope: "commands") to list available commands.',
                ],
              },
            ),
          ) as ToolJsonObject;
        } else {
          found = lookup.match;
          if (
            !isAccessAllowed(
              options.canAccess,
              commandAccessSubject(
                resolved.name,
                found.context.name,
                found.fullName,
                found.aggregate?.name,
              ),
            )
          ) {
            return toToolJsonValue(
              toolError(
                'forbidden',
                `Access denied to command "${found.fullName}" in service "${resolved.name}".`,
                {
                  hints: [
                    'Caller lacks permission for this command. Do not retry; choose an authorized command from catalog_discover(action: "list", scope: "commands").',
                  ],
                },
              ),
            ) as ToolJsonObject;
          }
        }
        const resolvedSchema = resolveManifestSchema(
          found.command.schema,
          manifest.$defs,
        );
        const exactNumberFields = exactNumberPathsFromSchema(resolvedSchema);
        const base = toToolJsonValue({
          ok: true,
          service: resolved.name,
          context: found.context.name,
          aggregate: found.aggregate?.name,
          command: found.fullName,
          aliases: found.command.aliases,
          description: found.command.description,
          creation: found.command.creation,
          idProperty: found.command.idProperty,
          idSource: found.aggregate?.idSource ?? 'assigned',
          routes: found.command.routes,
          produces: found.command.produces,
          safetyClass: found.safetyClass,
          allowed: isCommandAllowed(
            found.fullName,
            found.command,
            options.commandPolicy,
          ),
          exactNumberFields,
        }) as ToolJsonObject;
        return fitCommandSchemaPayload(base, resolvedSchema, maxBytes);
      } catch (error) {
        if (input.signal?.aborted) {
          return toToolJsonValue(
            formatClientError(error, input.signal),
          ) as ToolJsonObject;
        }
        const formatted = enrichClientError(
          formatClientError(error, input.signal),
          { command: input.command },
        );
        if (isDegradableCatalogError(error)) {
          const degradedItem = buildDegradedItem(
            resolved.name,
            'manifest',
            error,
            input.command,
          );
          return toToolJsonValue({
            ...formatted,
            degraded: [degradedItem],
          }) as ToolJsonObject;
        }
        return toToolJsonValue(formatted) as ToolJsonObject;
      }
    },

    async listRoutes(
      input: WowCatalogListRoutesInput,
    ): Promise<ToolJsonObject> {
      const resolved = targetServices(input.service);
      if (!resolved.ok) return resolved.error;
      const items: ToolJsonObject[] = [];
      const degraded: WowCatalogDegradedItem[] = [];
      const warnings: string[] = [];
      for (const serviceName of resolved.names) {
        if (
          !registry.hasManifest(serviceName) &&
          !registry.canFetchManifest(serviceName)
        ) {
          degraded.push({
            service: serviceName,
            source: 'routes',
            reason: 'manifest_fetch_disabled',
            message: `Runtime manifest fetch is disabled for service "${serviceName}" and no static manifest was provided.`,
          });
          continue;
        }
        try {
          const manifest = await registry.getManifest(
            serviceName,
            input.signal,
          );
          for (const ctx of manifest.contexts) {
            if (input.context && ctx.name !== input.context) continue;
            for (const route of ctx.routes ?? []) {
              if (
                !isAccessAllowed(options.canAccess, {
                  kind: 'route',
                  service: serviceName,
                  context: ctx.name,
                  name: route.name,
                  id: `${ctx.name}:${route.name}`,
                  method: route.route.method,
                })
              ) {
                continue;
              }
              items.push(
                toToolJsonValue({
                  service: serviceName,
                  context: ctx.name,
                  name: route.name,
                  method: route.route.method,
                  path: route.route.path,
                  description: route.description,
                  deprecated: route.deprecated === true,
                  parameters: route.parameters ?? [],
                  requestSchema:
                    route.request === undefined
                      ? undefined
                      : resolveManifestSchema(route.request, manifest.$defs),
                  responseSchema:
                    route.response === undefined
                      ? undefined
                      : resolveManifestSchema(route.response, manifest.$defs),
                  allowed: isRouteAllowed(ctx.name, route, options.routePolicy),
                }) as ToolJsonObject,
              );
            }
          }
        } catch (error) {
          if (input.signal?.aborted) {
            return toToolJsonValue(
              formatClientError(error, input.signal),
            ) as ToolJsonObject;
          }
          const item = buildDegradedItem(serviceName, 'routes', error);
          degraded.push(item);
          warnings.push(`${serviceName} routes: ${item.message}`);
        }
      }
      const { payload } = truncateListToBudget(
        items,
        (sliced, outputTruncated) => {
          const effectiveWarnings = outputTruncated
            ? [
                ...warnings,
                `Routes list was truncated (${sliced.length} of ${items.length} routes shown) to fit the output byte budget. Filter by context or service.`,
              ]
            : warnings;
          return {
            ok: true,
            routes: sliced,
            ...(degraded.length > 0
              ? { degraded: toToolJsonValue(degraded) }
              : {}),
            ...(effectiveWarnings.length > 0
              ? { warnings: effectiveWarnings }
              : {}),
            outputTruncated,
          };
        },
        maxBytes,
      );
      return payload;
    },
  };
}

const CATALOG_DISCOVER_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['action'],
  properties: {
    action: {
      type: 'string',
      enum: [
        'list',
        'model_descriptor',
        'command_schema',
        'routes',
        'list_routes',
      ],
      description:
        'Discovery operation: list catalog items, inspect a query model descriptor, inspect a command schema, or list custom service routes ("routes" or "list_routes").',
    },
    scope: {
      type: 'string',
      enum: ['contexts', 'aggregates', 'commands', 'datasets', 'routes', 'all'],
      description: 'Subset to list when action="list" (defaults to "all").',
    },
    service: {
      type: 'string',
      description: 'Optional logical service name in a multi-service setup.',
    },
    context: {
      type: 'string',
      description: 'Optional bounded context filter.',
    },
    keyword: {
      type: 'string',
      maxLength: 100,
      description:
        'Optional case-insensitive keyword filter for action="list" (matches names, titles, tags, or descriptions) and action="model_descriptor" (filters returned descriptor fields by path, title, description, or type).',
    },
    tag: {
      type: 'string',
      maxLength: 64,
      description: 'Optional dataset discovery tag filter.',
    },
    model: {
      type: 'object',
      additionalProperties: false,
      required: ['kind', 'context', 'name'],
      properties: {
        kind: { type: 'string', enum: ['snapshot', 'events', 'dataset'] },
        context: { type: 'string' },
        name: { type: 'string' },
      },
      description:
        'Target query model required when action="model_descriptor" (pass "model", not "target").',
    },
    command: {
      type: 'string',
      description: 'Full command name when action="command_schema".',
    },
    limit: {
      type: 'integer',
      minimum: 1,
      maximum: 100,
      description: 'Maximum items returned per list section (defaults to 30).',
    },
  },
};

/**
 * Builds the standalone `catalog_discover` tool for headless or client-only hosts.
 */
export function createCatalogDiscoverTool(
  provider: WowCatalogProvider,
): WowTool {
  return {
    name: 'catalog_discover',
    title: 'Discover Wow Catalog',
    description:
      'Discover Wow contexts, aggregates, commands, datasets, custom service routes, query model descriptors, and command JSON Schemas.',
    domain: 'catalog',
    safety: 'read',
    risk: 'safe',
    parameters: CATALOG_DISCOVER_PARAMETERS,
    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);
      const action = args.action;
      const service =
        typeof args.service === 'string' ? args.service : undefined;
      const context =
        typeof args.context === 'string' ? args.context : undefined;

      if (action === 'list') {
        if (
          args.scope !== undefined &&
          (typeof args.scope !== 'string' ||
            !VALID_CATALOG_SCOPES.has(args.scope))
        ) {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              `Invalid catalog_discover scope "${String(args.scope)}". Expected one of: ${[...VALID_CATALOG_SCOPES].join(', ')}.`,
              {
                hints: [
                  `Set scope to one of: ${[...VALID_CATALOG_SCOPES].join(', ')} (or omit scope for "all").`,
                ],
              },
            ),
          );
        }
        return provider.listCatalog({
          scope:
            typeof args.scope === 'string'
              ? (args.scope as WowCatalogScope)
              : undefined,
          service,
          context,
          keyword: typeof args.keyword === 'string' ? args.keyword : undefined,
          tag: typeof args.tag === 'string' ? args.tag : undefined,
          limit: typeof args.limit === 'number' ? args.limit : undefined,
          signal: ctx.signal,
        });
      }
      if (action === 'model_descriptor') {
        if (args.model === undefined && isPlainObject(args.target)) {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              'action="model_descriptor" uses "model" (not "target"): { kind, context, name }.',
              {
                hints: [
                  'Rename "target" to "model": { "action": "model_descriptor", "model": { "kind": "snapshot" | "events" | "dataset", "context": "<context>", "name": "<name>" } }.',
                ],
              },
            ),
          );
        }
        const parsedModel = parseModelTarget(args.model);
        if (!parsedModel.ok) {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              `action="model_descriptor" requires valid model: { kind, context, name } (${parsedModel.message}).`,
              {
                hints: [
                  'Pass model: { kind: "snapshot" | "events" | "dataset", context: "<context>", name: "<name>" } from catalog_discover(action: "list").',
                ],
              },
            ),
          );
        }
        const keyword =
          typeof args.keyword === 'string' && args.keyword.trim() !== ''
            ? args.keyword.trim()
            : undefined;
        return provider.describeModel({
          kind: parsedModel.target.kind,
          context: parsedModel.target.context,
          name: parsedModel.target.name,
          service,
          ...(keyword !== undefined ? { keyword } : {}),
          signal: ctx.signal,
        });
      }
      if (action === 'command_schema') {
        if (typeof args.command !== 'string' || args.command.trim() === '') {
          return toToolJsonValue(
            toolError(
              'invalid_arguments',
              'action="command_schema" requires a non-empty command name.',
              {
                hints: [
                  'Call catalog_discover(action: "list", scope: "commands") to list exact full command names, then pass command.',
                ],
              },
            ),
          );
        }
        return provider.describeCommand({
          command: args.command,
          service,
          signal: ctx.signal,
        });
      }
      if (action === 'routes' || action === 'list_routes') {
        return provider.listRoutes({
          service,
          context,
          signal: ctx.signal,
        });
      }
      return toToolJsonValue(
        toolError(
          'invalid_arguments',
          `Unsupported catalog_discover action "${String(action)}".`,
          {
            hints: [
              'Use one of the supported catalog_discover actions: "list", "model_descriptor", "command_schema", "routes", or "list_routes".',
            ],
          },
        ),
      );
    },
  };
}
