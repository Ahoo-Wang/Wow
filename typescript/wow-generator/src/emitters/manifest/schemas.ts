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

import type { ModuleSet } from '../../emit/moduleBuilder';
import {
  isObject,
  type JsonSchema,
  type ManifestContext,
  type ManifestDocument,
  schemaKey,
} from '../../manifest/document';
import type { ContextModel } from '../../manifest/model';
import { compareNames } from '../../naming/order';
import { addStatement, doc } from './generatedModule';

/**
 * Emits `<context>/schemas.ts` holding machine-readable JSON Schemas directly
 * from the Manifest: every `$defs` entry reachable from the context's
 * aggregates and service routes, plus structured maps of each aggregate's
 * state, command, and event schema references.
 */
export function emitContextSchemas(
  context: ContextModel,
  rawContext: ManifestContext,
  manifest: ManifestDocument,
  modules: ModuleSet,
): void {
  const allDefs = manifest.$defs ?? {};
  const reachable = collectReachableDefs(rawContext, allDefs);
  const defs: Record<string, JsonSchema> = {};
  for (const key of [...reachable].sort(compareNames)) {
    const schema = allDefs[key];
    if (schema !== undefined) {
      defs[key] = schema;
    }
  }

  const aggregates: Record<string, unknown> = {};
  for (const aggregate of rawContext.aggregates ?? []) {
    const commands: Record<string, unknown> = {};
    for (const command of aggregate.commands ?? []) {
      commands[command.name] = {
        schema: command.schema,
        ...(command.description === undefined
          ? {}
          : { description: command.description }),
        ...(command.creation === undefined
          ? {}
          : { creation: command.creation }),
        ...(command.idProperty === undefined
          ? {}
          : { idProperty: command.idProperty }),
      };
    }
    const events: Record<string, unknown> = {};
    for (const event of aggregate.events ?? []) {
      events[event.name] = {
        schema: event.schema,
        ...(event.description === undefined
          ? {}
          : { description: event.description }),
      };
    }
    aggregates[aggregate.name] = {
      state: aggregate.state.schema,
      commands,
      events,
    };
  }

  const routes: Record<string, unknown> = {};
  for (const route of rawContext.routes ?? []) {
    routes[route.name] = {
      method: route.route.method,
      path: route.route.path,
      ...(route.request === undefined ? {} : { request: route.request }),
      ...(route.response === undefined ? {} : { response: route.response }),
      ...(route.parameters === undefined
        ? {}
        : { parameters: route.parameters }),
      ...(route.description === undefined
        ? {}
        : { description: route.description }),
    };
  }

  const payload = {
    context: context.name,
    $defs: defs,
    aggregates,
    ...(Object.keys(routes).length === 0 ? {} : { routes }),
  };

  const module = modules.module(`${context.directory}/schemas.ts`);
  const name = `${context.typeName}Schemas`;
  addStatement(
    module,
    `${doc([
      `Machine-readable JSON Schemas of \`${context.name}\`, emitted directly from its Manifest: \`$defs\` holds every schema definition referenced by this context, and \`aggregates\` maps each aggregate to its state, command, and event schema references.`,
    ])}export const ${name} = ${JSON.stringify(payload, null, 2)} as const;`,
  );
}

function collectReachableDefs(
  context: ManifestContext,
  defs: Readonly<Record<string, JsonSchema>>,
): Set<string> {
  const queue: string[] = [];
  const enqueue = (ref: unknown): void => {
    if (typeof ref === 'string') {
      const key = schemaKey(ref);
      if (key !== undefined) queue.push(key);
    } else if (ref !== undefined && ref !== null) {
      collectRefsFromNode(ref, queue);
    }
  };

  for (const aggregate of context.aggregates ?? []) {
    enqueue(aggregate.state.schema);
    for (const command of aggregate.commands ?? []) {
      enqueue(command.schema);
    }
    for (const event of aggregate.events ?? []) {
      enqueue(event.schema);
    }
  }
  for (const route of context.routes ?? []) {
    enqueue(route.request);
    enqueue(route.response);
    enqueue(route.parameters);
  }

  const visited = new Set<string>();
  while (queue.length > 0) {
    const key = queue.pop()!;
    if (visited.has(key)) continue;
    visited.add(key);
    const schema = defs[key];
    if (schema !== undefined) {
      collectRefsFromNode(schema, queue);
    }
  }
  return visited;
}

function collectRefsFromNode(node: unknown, out: string[]): void {
  if (Array.isArray(node)) {
    for (const item of node) collectRefsFromNode(item, out);
    return;
  }
  if (!isObject(node)) return;
  const ref = node.$ref;
  if (typeof ref === 'string') {
    const key = schemaKey(ref);
    if (key !== undefined) out.push(key);
  }
  for (const value of Object.values(node)) {
    if (typeof value === 'object' && value !== null) {
      collectRefsFromNode(value, out);
    }
  }
}
