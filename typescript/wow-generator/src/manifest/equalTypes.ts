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
  copyExactNumberSources,
  exactNumberSource,
} from '../naming/numberSources';
import { compareNames } from '../naming/order';
import {
  isObject,
  type JsonSchema,
  type ManifestDocument,
  schemaKey,
} from './document';
import { holdsSchemaValues, SCHEMA_NAMED_MAP_KEYS } from './schemaTypes';
import { packagesOf, qualifiedName } from './typeNames';

/** What a definition says of the class it is written from, which a public port's document leaves out. */
const CLASS_KEYWORDS: ReadonlySet<string> = new Set([
  'x-wow-class',
  'x-wow-given-up',
  'x-wow-json-alias',
  'x-wow-json-reader',
]);

/** The keyword a definition describes itself by, a command's as its aggregate's entry does. */
const DESCRIPTION = 'description';

/**
 * `manifest` with every reference to a definition that says the same as
 * another of its simple name naming the first of them, so the generated code
 * declares one type for both. A command or an event several aggregates take is
 * a definition of each (`shop.cart.Close`, `shop.order.Close`), whose types
 * would otherwise be told apart by their aggregates' names (#8671).
 *
 * Definitions are compared with their words, which document the type, and
 * without what they say of their classes, so a contract and the public port's
 * document of one service generate the same. One without a description of its
 * own is one with those that share one, and takes it: only an aggregate's entry
 * describes a command, not the class a value holds (`shop.Close`).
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
  const firsts = firstsOf(defs, keys, preferredNames);
  if (firsts.size === new Set(firsts.values()).size) return manifest;
  const keyOf = (key: string): string => firsts.get(key) ?? key;
  const descriptions = new Map(
    keys
      .filter(key => descriptionOf(defs[key]) !== undefined)
      .map(key => [keyOf(key), descriptionOf(defs[key])]),
  );
  /** `schema` described as the definitions it is one with are. */
  const described = (key: string, schema: JsonSchema): JsonSchema => {
    if (!descriptions.has(key) || descriptionOf(schema) !== undefined) {
      return schema;
    }
    const copy = { ...schema, [DESCRIPTION]: descriptions.get(key) };
    copyExactNumberSources(schema, copy);
    return copy;
  };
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
        described(key, renamed(schema, keyOf) as JsonSchema),
      ]),
    ),
  };
}

/**
 * The first of `keys` each of them says the same as, itself for the first:
 * those of one simple name are taken as one, then told apart by what they say
 * until nothing more tells two apart, so definitions that refer to themselves,
 * or to each other, are one when all they refer to is.
 */
function firstsOf(
  defs: Readonly<Record<string, JsonSchema>>,
  keys: readonly string[],
  preferredNames: ReadonlyMap<string, string>,
): ReadonlyMap<string, string> {
  let firsts: ReadonlyMap<string, string> = new Map();
  /** Tells apart those `said` says otherwise of; whether there were any. */
  const split = (said: (key: string) => unknown): boolean => {
    const seen = new Map<string, string>();
    const next = new Map<string, string>();
    for (const key of keys) {
      const one = JSON.stringify([firsts.get(key), said(key)]);
      if (!seen.has(one)) seen.set(one, key);
      next.set(key, seen.get(one)!);
    }
    const before = new Set(firsts.values()).size;
    firsts = next;
    return seen.size > before;
  };
  const keyOf = (key: string): string => firsts.get(key) ?? key;
  /** How many descriptions the definitions a key is one with so far have. */
  const words = (): ((key: string) => number) => {
    const told = new Map<string, Set<unknown>>();
    for (const key of keys) {
      const description = descriptionOf(defs[key]);
      if (description === undefined) continue;
      told.set(
        keyOf(key),
        (told.get(keyOf(key)) ?? new Set()).add(description),
      );
    }
    return key => told.get(keyOf(key))?.size ?? 0;
  };
  split(key => qualifiedName(key, 0, preferredNames));
  for (let apart = true; apart;) {
    while (split(key => withoutOwnWords(renamed(defs[key], keyOf))));
    // Known to say the same but for their descriptions: several are as many types.
    const described = words();
    apart = split(key => described(key) > 1 && descriptionOf(defs[key]));
  }
  return firsts;
}

/** The description `schema` has of itself. */
function descriptionOf(schema: JsonSchema): unknown {
  return schema[DESCRIPTION];
}

/** The text of `schema` without its own description, and without the classes it and what it holds are written from. */
function withoutOwnWords(schema: unknown): string {
  const copy = { ...(schema as JsonSchema), [DESCRIPTION]: undefined };
  if (isObject(schema)) copyExactNumberSources(schema, copy);
  return JSON.stringify(
    copy,
    function (this: unknown, keyword: string, value: unknown) {
      if (CLASS_KEYWORDS.has(keyword)) return undefined;
      if (
        typeof value === 'number' &&
        typeof this === 'object' &&
        this !== null
      ) {
        const source = exactNumberSource(this, keyword);
        if (source !== undefined) return { $exactNumber: source };
      }
      return value;
    },
  );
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
  const result = Object.fromEntries(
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
  copyExactNumberSources(node, result);
  return result;
}
