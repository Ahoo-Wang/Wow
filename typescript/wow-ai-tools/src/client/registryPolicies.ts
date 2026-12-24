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
  type AggregateManifest,
  type CommandManifest,
  type ContextManifest,
  LifecycleCommands,
  type Manifest,
  type ServiceRouteManifest,
} from '@ahoo-wang/wow-client';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { toToolJsonValue } from '../core/budget.js';
import type { ToolJsonObject, WowCatalogModelKind } from '../core/contract.js';
import { readableMetrics } from './redact.js';
import {
  type CommandSafetyClass,
  type FindCommandResult,
  normalizeModelName,
  type ResolvedManifestCommand,
  type ResolvedManifestRoute,
} from './registryErrors.js';
import type {
  WowCatalogAccessSubject,
  WowCommandPolicy,
  WowModelTarget,
  WowRoutePolicy,
} from './types.js';

const LIFECYCLE_COMMAND_SET: ReadonlySet<string> = new Set(
  Object.values(LifecycleCommands),
);

export function isAccessAllowed(
  canAccess: ((subject: WowCatalogAccessSubject) => boolean) | undefined,
  subject: WowCatalogAccessSubject,
): boolean {
  return canAccess === undefined ? true : canAccess(subject);
}

/**
 * Builds a canonical {@link WowCatalogAccessSubject} for a snapshot, events,
 * or dataset query model target.
 */
export function modelAccessSubject(
  service: string,
  target: WowModelTarget,
): WowCatalogAccessSubject {
  const normalizedName = normalizeModelName(target.context, target.name);
  if (target.kind === 'dataset') {
    return {
      kind: 'dataset',
      service,
      context: target.context,
      name: normalizedName,
      id: `${target.context}.${normalizedName}`,
    };
  }
  return {
    kind: 'aggregate',
    service,
    context: target.context,
    aggregate: normalizedName,
    name: normalizedName,
    id: `${target.context}.${normalizedName}`,
  };
}

/** Converts a thrown client/network/problem error into a structured tool error. */

export function classifyCommand(
  fullName: string,
  command: CommandManifest,
): { readonly safetyClass: CommandSafetyClass; readonly destructive: boolean } {
  const isLifecycle = LIFECYCLE_COMMAND_SET.has(fullName);
  const hasDelete = command.routes.some(route => route.method === 'DELETE');
  if (command.system === true) {
    return { safetyClass: 'system', destructive: true };
  }
  if (isLifecycle || hasDelete) {
    return { safetyClass: 'destructive', destructive: true };
  }
  if (command.creation === 'required') {
    return { safetyClass: 'create', destructive: false };
  }
  return { safetyClass: 'mutate', destructive: false };
}

/** Whether a command is permitted by `commandPolicy`. */
export function isCommandAllowed(
  fullName: string,
  command: CommandManifest,
  policy: WowCommandPolicy | undefined,
): boolean {
  if (!policy?.enabled || command.internal === true) return false;
  if (!policy.allowedCommands.includes(fullName)) return false;
  const { destructive } = classifyCommand(fullName, command);
  return !destructive || policy.allowDestructive === true;
}

/** Whether a service route is permitted by `routePolicy`. */
export function isRouteAllowed(
  contextName: string,
  route: ServiceRouteManifest,
  policy: WowRoutePolicy | undefined,
): boolean {
  if (!policy?.enabled) return false;
  const key = `${contextName}:${route.name}`;
  if (!policy.allowedRoutes.includes(key)) return false;
  return route.route.method === 'GET' || policy.allowWriteMethods === true;
}

/** The aggregate `context` / `name` as `manifest` lists it, if it does. */

export function summarizeDescriptor(
  descriptor: QueryModelDescriptor,
): ToolJsonObject {
  return toToolJsonValue({
    model: descriptor.model,
    version: descriptor.version,
    timeZone: descriptor.timeZone,
    record: descriptor.record,
    limits: descriptor.limits,
    analysis: descriptor.analysis,
    elements: descriptor.elements,
    constraints: descriptor.constraints,
    ...(descriptor.metrics === undefined
      ? {}
      : { metrics: readableMetrics(descriptor) }),
    ...(descriptor.access === undefined ? {} : { access: descriptor.access }),
  }) as ToolJsonObject;
}

/** One command yielded from a manifest, with its owning context and optional aggregate. */
export interface ManifestCommandEntry {
  readonly context: ContextManifest;
  readonly aggregate?: AggregateManifest;
  readonly command: CommandManifest;
  readonly fullName: string;
}

/**
 * Yields every command declared in `context` — aggregate commands first, then
 * context-level commands — including internal ones so `findManifestCommand`
 * can match them while catalog listings filter `internal === true` out.
 */
export function* commandsInContext(
  context: ContextManifest,
): Generator<ManifestCommandEntry> {
  for (const aggregate of context.aggregates) {
    for (const command of aggregate.commands) {
      yield {
        context,
        aggregate,
        command,
        fullName: command.system
          ? command.name
          : `${context.name}.${aggregate.name}.${command.name}`,
      };
    }
  }
  for (const command of context.commands ?? []) {
    yield { context, command, fullName: command.name };
  }
}

/** Yields every command declared across all contexts of `manifest`. */
export function* commandsOf(
  manifest: Manifest,
): Generator<ManifestCommandEntry> {
  for (const context of manifest.contexts) yield* commandsInContext(context);
}

/** Builds the canonical {@link WowCatalogAccessSubject} for a custom service route. */
export function routeAccessSubject(
  service: string,
  context: string,
  route: ServiceRouteManifest,
): WowCatalogAccessSubject {
  return {
    kind: 'route',
    service,
    context,
    name: route.name,
    id: `${context}:${route.name}`,
    method: route.route.method,
  };
}

/** Builds a catalog route listing entry shared by `listCatalog` and `listCatalogRoutes`. */
export function catalogRouteEntry(
  service: string,
  context: string,
  route: ServiceRouteManifest,
  routePolicy: WowRoutePolicy | undefined,
  extra?: Record<string, unknown>,
): ToolJsonObject {
  return toToolJsonValue({
    service,
    context,
    name: route.name,
    method: route.route.method,
    path: route.route.path,
    description: route.description,
    deprecated: route.deprecated === true,
    ...extra,
    allowed: isRouteAllowed(context, route, routePolicy),
  }) as ToolJsonObject;
}

/**
 * Finds a command in a Manifest by full name, alias, or short name, detecting
 * multi-aggregate ambiguity (for example lifecycle commands shared by several
 * aggregates) unless disambiguated by `targetAggregate`.
 */
export function findManifestCommand(
  serviceName: string,
  manifest: Manifest,
  commandName: string,
  targetAggregate?: { readonly context: string; readonly name: string },
): FindCommandResult {
  const matches: ResolvedManifestCommand[] = [];
  for (const entry of commandsOf(manifest)) {
    if (
      targetAggregate !== undefined &&
      (entry.aggregate === undefined ||
        entry.context.name !== targetAggregate.context ||
        entry.aggregate.name !== targetAggregate.name)
    ) {
      continue;
    }
    const matchesName =
      entry.fullName === commandName ||
      entry.command.aliases.includes(commandName) ||
      (entry.aggregate !== undefined && entry.command.name === commandName);
    if (!matchesName) continue;
    const { safetyClass, destructive } = classifyCommand(
      entry.fullName,
      entry.command,
    );
    matches.push({
      service: serviceName,
      context: entry.context,
      ...(entry.aggregate === undefined ? {} : { aggregate: entry.aggregate }),
      command: entry.command,
      fullName: entry.fullName,
      safetyClass,
      destructive,
    });
  }
  if (matches.length === 0) return { status: 'not_found' };
  if (matches.length === 1) return { status: 'found', match: matches[0] };
  return {
    status: 'ambiguous',
    candidates: matches.map(m =>
      m.aggregate
        ? `${m.context.name}.${m.aggregate.name} (${m.fullName})`
        : `${m.context.name} (${m.fullName})`,
    ),
    matches,
  };
}

/** Finds a custom service route in a Manifest by context and route name. */
export function findManifestRoute(
  serviceName: string,
  manifest: Manifest,
  contextName: string,
  routeName: string,
): ResolvedManifestRoute | undefined {
  const context = manifest.contexts.find(item => item.name === contextName);
  const route = context?.routes?.find(item => item.name === routeName);
  if (!context || !route) return undefined;
  return {
    service: serviceName,
    context,
    route,
    key: `${context.name}:${route.name}`,
  };
}

export function listedAggregate(
  manifest: Manifest,
  context: string,
  name: string,
): { readonly context: string; readonly name: string } | undefined {
  const ctx = manifest.contexts.find(item => item.name === context);
  const agg = ctx?.aggregates.find(item => item.name === name);
  return ctx === undefined || agg === undefined
    ? undefined
    : { context: ctx.name, name: agg.name };
}

/** The key of a model's cached descriptor, one per model whatever its names hold. */
export function descriptorKey(
  serviceName: string,
  kind: WowCatalogModelKind,
  context: string,
  name: string,
): string {
  return JSON.stringify([serviceName, kind, context, name]);
}
