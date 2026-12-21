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
  type CommandManifest,
  LifecycleCommands,
  type Manifest,
  type ServiceRouteManifest,
} from '@ahoo-wang/wow-client';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { toToolJsonValue } from '../core/budget.js';
import type {
  ToolJsonObject,
  ToolJsonValue,
  WowCatalogModelKind,
} from '../core/contract.js';
import { ownValue, setOwnKey } from '../core/ownKeys.js';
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

/**
 * Recursively resolves `#/$defs/<key>` references inside a Manifest JSON Schema
 * with cycle protection and depth cap.
 */
export function resolveManifestSchema(
  schemaOrRef: unknown,
  defs: Readonly<Record<string, Readonly<Record<string, unknown>>>>,
  seen: ReadonlySet<string> = new Set(),
  depth = 0,
): ToolJsonValue {
  if (depth > 8 || schemaOrRef === null || schemaOrRef === undefined) {
    return null;
  }
  if (typeof schemaOrRef === 'string') {
    return resolveRefString(schemaOrRef, defs, seen, depth);
  }
  if (Array.isArray(schemaOrRef)) {
    return schemaOrRef.map(item =>
      resolveManifestSchema(item, defs, seen, depth + 1),
    );
  }
  if (typeof schemaOrRef === 'object') {
    const obj = schemaOrRef as Record<string, unknown>;
    if (typeof obj.$ref === 'string') {
      const resolved = resolveRefString(obj.$ref, defs, seen, depth);
      if (
        resolved !== null &&
        typeof resolved === 'object' &&
        !Array.isArray(resolved)
      ) {
        const rest: Record<string, ToolJsonValue> = {
          ...(resolved as ToolJsonObject),
        };
        for (const [k, v] of Object.entries(obj)) {
          if (k === '$ref') continue;
          setOwnKey(rest, k, resolveManifestSchema(v, defs, seen, depth + 1));
        }
        return rest;
      }
      return resolved;
    }
    const out: Record<string, ToolJsonValue> = {};
    for (const [key, val] of Object.entries(obj)) {
      if (val === undefined) continue;
      setOwnKey(out, key, resolveManifestSchema(val, defs, seen, depth + 1));
    }
    return out;
  }
  return toToolJsonValue(schemaOrRef);
}

function resolveRefString(
  ref: string,
  defs: Readonly<Record<string, Readonly<Record<string, unknown>>>>,
  seen: ReadonlySet<string>,
  depth: number,
): ToolJsonValue {
  const prefix = '#/$defs/';
  if (!ref.startsWith(prefix)) return ref;
  const key = ref.slice(prefix.length);
  if (seen.has(key)) return { $ref: ref };
  const target = ownValue(defs, key);
  if (!target) return { $ref: ref };
  const nextSeen = new Set(seen);
  nextSeen.add(key);
  return resolveManifestSchema(target, defs, nextSeen, depth + 1);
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
  for (const context of manifest.contexts) {
    for (const aggregate of context.aggregates) {
      if (
        targetAggregate !== undefined &&
        (context.name !== targetAggregate.context ||
          aggregate.name !== targetAggregate.name)
      ) {
        continue;
      }
      for (const cmd of aggregate.commands) {
        const fullName = cmd.system
          ? cmd.name
          : `${context.name}.${aggregate.name}.${cmd.name}`;
        if (
          fullName === commandName ||
          cmd.aliases.includes(commandName) ||
          cmd.name === commandName
        ) {
          const { safetyClass, destructive } = classifyCommand(fullName, cmd);
          matches.push({
            service: serviceName,
            context,
            aggregate,
            command: cmd,
            fullName,
            safetyClass,
            destructive,
          });
        }
      }
    }
    if (targetAggregate === undefined) {
      for (const cmd of context.commands ?? []) {
        const fullName = cmd.name;
        if (fullName === commandName || cmd.aliases.includes(commandName)) {
          const { safetyClass, destructive } = classifyCommand(fullName, cmd);
          matches.push({
            service: serviceName,
            context,
            command: cmd,
            fullName,
            safetyClass,
            destructive,
          });
        }
      }
    }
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
