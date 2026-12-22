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

import { compareNames } from '../naming/order';
import {
  isObject,
  type JsonSchema,
  type ManifestDocument,
  schemaKey,
} from './document';
import { holdsSchemaValues, SCHEMA_NAMED_MAP_KEYS } from './schemaTypes';
import { packagesOf, qualifiedName } from './typeNames';

/** The keyword that names the class a definition is written from, which a public port's document leaves out. */
const CLASS_KEYWORD = 'x-wow-class';

/**
 * `manifest` with every reference to a definition that says the same as
 * another of its simple name naming the first of them, so the generated code
 * declares one type for both. A command or an event several aggregates take is
 * a definition of each (`shop.cart.Close`, `shop.order.Close`), whose types
 * would otherwise be told apart by their aggregates' names (#8671).
 *
 * Definitions are compared with their words, which document the type, and
 * without the class each is written from, so a contract and the public port's
 * document of one service generate the same. Two that differ only in what they
 * refer to are one as soon as that is.
 *
 * @param manifest - The Manifest
 * @param preferredNames - The simple names of the keys not named by their own
 */
export function mergeEqualTypes(
  manifest: ManifestDocument,
  preferredNames: ReadonlyMap<string, string>,
): ManifestDocument {
  const defs = manifest.$defs ?? {};
  // The least qualified first: the one the others are named as.
  const keys = Object.keys(defs)
    .filter(key => isObject(defs[key]))
    .sort((a, b) => packagesOf(a) - packagesOf(b) || compareNames(a, b));
  const firsts = new Map<string, string>();
  const keyOf = (key: string): string => {
    const first = firsts.get(key);
    return first === undefined ? key : keyOf(first);
  };
  for (let found = true; found;) {
    found = false;
    const seen = new Map<string, string>();
    for (const key of keys) {
      if (firsts.has(key)) continue;
      const said = JSON.stringify(
        [qualifiedName(key, 0, preferredNames), renamed(defs[key], keyOf)],
        (keyword, value: unknown) =>
          keyword === CLASS_KEYWORD ? undefined : value,
      );
      const first = seen.get(said);
      if (first === undefined) {
        seen.set(said, key);
      } else {
        firsts.set(key, first);
        found = true;
      }
    }
  }
  if (firsts.size === 0) return manifest;
  const refOf = (ref: string): string => renamedRef(ref, keyOf);
  /** The inline schema `member` of a route, renamed; nothing when it has none. */
  const inline = (member: 'request' | 'response', schema: unknown) =>
    schema === undefined ? {} : { [member]: renamed(schema, keyOf) };
  return {
    ...manifest,
    contexts: manifest.contexts.map(context => ({
      ...context,
      aggregates: (context.aggregates ?? []).map(aggregate => ({
        ...aggregate,
        state: { ...aggregate.state, schema: refOf(aggregate.state.schema) },
        commands: (aggregate.commands ?? []).map(command => ({
          ...command,
          schema: refOf(command.schema),
        })),
        events: (aggregate.events ?? []).map(event => ({
          ...event,
          schema: refOf(event.schema),
        })),
      })),
      routes: (context.routes ?? []).map(route => ({
        ...route,
        parameters: (route.parameters ?? []).map(parameter => ({
          ...parameter,
          schema: renamed(parameter.schema, keyOf),
        })),
        ...inline('request', route.request),
        ...inline('response', route.response),
      })),
    })),
    $defs: Object.fromEntries(
      Object.entries(defs).map(([key, schema]) => [
        key,
        renamed(schema, keyOf) as JsonSchema,
      ]),
    ),
  };
}

/** `ref` naming the key `keyOf` gives the one it names. */
function renamedRef(ref: string, keyOf: (key: string) => string): string {
  const key = schemaKey(ref);
  return key === undefined
    ? ref
    : ref.slice(0, ref.length - key.length) + keyOf(key);
}

/** The schema `node` with every reference in it `renamedRef`; a value it holds is left as it is. */
function renamed(node: unknown, keyOf: (key: string) => string): unknown {
  if (Array.isArray(node)) return node.map(item => renamed(item, keyOf));
  if (!isObject(node)) return node;
  return Object.fromEntries(
    Object.entries(node).map(([keyword, value]) => {
      if (keyword === '$ref' && typeof value === 'string') {
        return [keyword, renamedRef(value, keyOf)];
      }
      if (holdsSchemaValues(keyword)) return [keyword, value];
      if (SCHEMA_NAMED_MAP_KEYS.has(keyword) && isObject(value)) {
        return [
          keyword,
          Object.fromEntries(
            Object.entries(value).map(([name, schema]) => [
              name,
              renamed(schema, keyOf),
            ]),
          ),
        ];
      }
      return [keyword, renamed(value, keyOf)];
    }),
  );
}
