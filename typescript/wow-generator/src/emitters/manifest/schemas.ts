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
import { SchemaTypes } from '../../manifest/schemaTypes';
import { compareNames } from '../../naming/order';
import { addStatement, doc } from './generatedModule';

/**
 * Emits `<context>/schemas.ts` holding machine-readable JSON Schemas directly
 * from the Manifest: every `$defs` entry reachable from the context's
 * aggregates and service routes, plus structured maps of each aggregate's
 * state, command, and event schema references. Beside them it declares which
 * `$defs` keys are enums and the values of each, so that a UI's label map is
 * checked when it compiles.
 */
export function emitContextSchemas(
  context: ContextModel,
  rawContext: ManifestContext,
  manifest: ManifestDocument,
  modules: ModuleSet,
): void {
  const includedAggregates = new Set(context.aggregates.map(a => a.name));
  const rawAggregates = (rawContext.aggregates ?? [])
    .filter(aggregate => includedAggregates.has(aggregate.name))
    .map(aggregate => ({
      ...aggregate,
      commands: (aggregate.commands ?? []).filter(
        command => command.internal !== true,
      ),
    }));
  const allDefs = manifest.$defs ?? {};
  const types = new SchemaTypes(allDefs);
  const roots = new Set<string>();
  const addRoot = (ref: unknown): void => {
    if (typeof ref === 'string') {
      const key = schemaKey(ref);
      if (key !== undefined) roots.add(key);
    } else if (ref !== undefined && ref !== null) {
      types.references(ref, roots);
    }
  };
  for (const aggregate of rawAggregates) {
    addRoot(aggregate.state.schema);
    for (const command of aggregate.commands) addRoot(command.schema);
    for (const event of aggregate.events ?? []) addRoot(event.schema);
  }
  for (const route of rawContext.routes ?? []) {
    addRoot(route.request);
    addRoot(route.response);
    addRoot(route.parameters);
  }
  const defs = Object.create(null) as Record<string, JsonSchema>;
  const enumDefKeys: string[] = [];
  for (const key of types.closure(roots).sort(compareNames)) {
    const schema = Object.prototype.hasOwnProperty.call(allDefs, key)
      ? allDefs[key]
      : undefined;
    if (schema !== undefined) {
      defs[key] = schema;
      if (
        isObject(schema) &&
        Array.isArray(schema.enum) &&
        schema.enum.length > 0
      ) {
        enumDefKeys.push(key);
      }
    }
  }

  const aggregates = Object.create(null) as Record<string, unknown>;
  for (const aggregate of rawAggregates) {
    const commands = Object.create(null) as Record<string, unknown>;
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
    const events = Object.create(null) as Record<string, unknown>;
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

  const routes = Object.create(null) as Record<string, unknown>;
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
    ])}export const ${name} = ${formatTsLiteral(payload, 0)} as const;`,
  );
  const enumKeys = `${context.typeName}EnumDefKeys`;
  const enumKey = `${context.typeName}EnumDefKey`;
  const enumValue = `${context.typeName}EnumValue`;
  addStatement(
    module,
    `${doc([
      `The \`$defs\` keys of \`${name}\` whose schema is an enum, sorted.`,
    ])}export const ${enumKeys} = ${formatTsLiteral(enumDefKeys, 0)} as const;`,
  );
  addStatement(
    module,
    `${doc([
      `A \`$defs\` key of \`${name}\` whose schema is an enum. Key a UI label map by it, \`{ [K in ${enumKey}]: Record<${enumValue}<K>, string> }\`, and a missing, renamed or unknown enum or value fails to compile.`,
    ])}export type ${enumKey} = (typeof ${enumKeys})[number];`,
  );
  // `Extract` makes the type a property key while `K` is still open, which the
  // `Record` of a label map mapped over the keys asks for. Constraining `V`
  // itself would turn an enum that lists `null` into `never`.
  addStatement(
    module,
    `${doc([
      `The values of the enum \`K\` of \`${name}.$defs\` that can key a label map: its strings and numbers, without a \`null\` it lists.`,
    ])}export type ${enumValue}<K extends ${enumKey}> =
  (typeof ${name}.$defs)[K] extends {
    readonly enum: readonly (infer V)[];
  }
    ? Extract<V, string | number>
    : never;`,
  );
}

/**
 * Serializes a JSON-compatible value into TypeScript literal syntax while
 * preserving `"__proto__"` keys as computed properties (`['__proto__']: ...`)
 * so they remain own data properties at runtime instead of setting the
 * object's prototype (#9889).
 */
function formatTsLiteral(value: unknown, depth: number): string {
  if (value === null || typeof value !== 'object') {
    return JSON.stringify(value);
  }
  const indent = '  '.repeat(depth);
  const childIndent = '  '.repeat(depth + 1);
  if (Array.isArray(value)) {
    if (value.length === 0) return '[]';
    const items = value.map(
      item => `${childIndent}${formatTsLiteral(item, depth + 1)}`,
    );
    return `[\n${items.join(',\n')}\n${indent}]`;
  }
  const entries = Object.entries(value as Record<string, unknown>).filter(
    ([, v]) => v !== undefined,
  );
  if (entries.length === 0) return '{}';
  const lines = entries.map(([key, v]) => {
    const keyLiteral =
      key === '__proto__' ? "['__proto__']" : JSON.stringify(key);
    return `${childIndent}${keyLiteral}: ${formatTsLiteral(v, depth + 1)}`;
  });
  return `{\n${lines.join(',\n')}\n${indent}}`;
}
