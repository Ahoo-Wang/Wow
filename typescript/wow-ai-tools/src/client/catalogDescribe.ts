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

import type { WowCatalogDescribeCommandInput, WowCatalogDescribeModelInput, WowCatalogListRoutesInput } from '@ahoo-wang/wow-client/dsl';
import { toToolJsonValue, truncateListToBudget } from '../core/budget.js';
import type { ToolJsonObject } from '../core/contract.js';
import { commandAccessSubject, exactNumberPathsFromSchema, fitCommandSchemaPayload, matchesKeyword, resolveCatalogServices } from './catalogHelpers.js';
import { isArrayField } from './descriptorValidation.js';
import { enrichClientError, formatBoundedList, suggestClosestNames } from './errorHints.js';
import type { ListedModel, ResolvedManifestCommand } from './registryErrors.js';
import { buildDegradedItem, formatClientError, isAccessAllowed, isCommandAllowed, isDegradableCatalogError, isRouteAllowed, modelAccessSubject, resolveManifestSchema, type ServiceRegistry, summarizeDescriptor, toolError, withUncheckedWarning } from './serviceRegistry.js';
import type { WowCatalogDegradedItem, WowCatalogProviderOptions } from './types.js';

export interface CatalogDescribeContext {
  readonly registry: ServiceRegistry;
  readonly options: WowCatalogProviderOptions;
  readonly maxBytes: number;
}

export async function describeCatalogModel(
  ctx: CatalogDescribeContext,
  input: WowCatalogDescribeModelInput,
): Promise<ToolJsonObject> {
  const { registry, options, maxBytes } = ctx;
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
}

export async function describeCatalogCommand(
  ctx: CatalogDescribeContext,
  input: WowCatalogDescribeCommandInput,
): Promise<ToolJsonObject> {
  const { registry, options, maxBytes } = ctx;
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
}

export async function listCatalogRoutes(
  ctx: CatalogDescribeContext,
  input: WowCatalogListRoutesInput,
): Promise<ToolJsonObject> {
  const { registry, options, maxBytes } = ctx;
      const resolved = resolveCatalogServices(registry, input.service);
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
}
