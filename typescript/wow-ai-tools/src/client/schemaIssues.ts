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

import type {
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowToolErrorCode,
} from '../core/contract.js';
import { stableFingerprint } from '../core/fingerprint.js';
import { hasOwnKey, ownValue } from '../core/ownKeys.js';
import { formatBoundedList } from '../core/textUtils.js';
import { isPlainObject } from './descriptorValidation.js';
import {
  definitionKeyOf,
  EXACT_NUMBER_FORMATS,
  isComputed,
  type ManifestDefinitions,
  requiredOf,
  type SchemaPart,
  schemaPartsOf,
} from './manifestSchema.js';
import type { WowToolErrorOutput } from './types.js';

export interface ToolArgRule {
  readonly code?: WowToolErrorCode;
  readonly hint?: string;
}

export interface ValidateToolArgsOptions {
  /** Top-level keys whose `null` value is passed over instead of refused. */
  readonly passOverNull?: readonly string[] | ((key: string) => boolean);
  /** Top-level object keys whose selected `null` properties are passed over. */
  readonly stripNullIn?: Readonly<Record<string, (key: string) => boolean>>;
  /** Paths whose schema upper bound (`maximum`/`maxLength`/`maxItems`) is clamped/truncated instead of refused. */
  readonly ignoreUpperBound?: ReadonlySet<string>;
  readonly defaultCode?: WowToolErrorCode;
  readonly defaultHint?: string;
  readonly rules?: Readonly<Record<string, ToolArgRule>>;
}

function stripNullEntries(
  obj: ToolJsonObject,
  allowed: (key: string) => boolean,
): ToolJsonObject {
  const entries = Object.entries(obj);
  if (!entries.some(([key, value]) => value === null && allowed(key))) {
    return obj;
  }
  return Object.fromEntries(
    entries.filter(([key, value]) => !(value === null && allowed(key))),
  );
}

/**
 * Validates a tool call's `args` against its own `parameters` JSON Schema via
 * {@link SchemaReader}, returning the first error with its per-argument code
 * and hint, or `undefined` when valid.
 */
export function validateToolArgs(
  args: ToolJsonObject,
  schema: ToolSchemaObject,
  options: ValidateToolArgsOptions = {},
): WowToolErrorOutput | undefined {
  let checked =
    options.passOverNull === undefined
      ? args
      : stripNullEntries(
          args,
          typeof options.passOverNull === 'function'
            ? options.passOverNull
            : (
                set => (key: string) =>
                  set.has(key)
              )(new Set(options.passOverNull)),
        );
  if (options.stripNullIn) {
    for (const [key, allowed] of Object.entries(options.stripNullIn)) {
      const sub = ownValue(checked, key);
      if (isPlainObject(sub)) {
        const cleaned = stripNullEntries(sub, allowed);
        if (cleaned !== sub) checked = { ...checked, [key]: cleaned };
      }
    }
  }
  const issues = [
    ...new Set(
      new SchemaReader(
        {},
        { strictNumbers: true, ignoreUpperBound: options.ignoreUpperBound },
      ).issuesAt(checked, schema, ''),
    ),
  ];
  if (issues.length === 0) return undefined;
  const path = /"([^"]+)"/.exec(issues[0])?.[1] ?? '';
  const root = path.split(/[.[]/, 1)[0];
  const rule =
    options.rules?.[path] ??
    (path !== root ? options.rules?.[`${root}.*`] : undefined) ??
    options.rules?.[root];
  const code = rule?.code ?? options.defaultCode ?? 'invalid_arguments';
  const hint = rule?.hint ?? options.defaultHint;
  return {
    ok: false,
    code,
    message: issues.join(' '),
    ...(hint === undefined ? {} : { hints: [hint] }),
  };
}

/**
 * Why `body` is not what `schema`, a schema over a Manifest's `defs`, takes:
 * one line an issue, none when nothing is wrong that this reader can tell.
 * It judges a type, a constant, an enumeration, a bound, an object's names,
 * the keys of a map, an array's items and the alternatives of a value. What it does not judge
 * (any other keyword, a reference to nothing) is left to the service, which
 * reads the body itself.
 */
export function schemaIssues(
  body: ToolJsonObject,
  schema: unknown,
  defs: ManifestDefinitions,
): string[] {
  return [...new Set(new SchemaReader(defs).issuesAt(body, schema, ''))];
}

export class SchemaReader {
  /**
   * What each object or array was answered under each schema: a value under
   * alternatives of a recursive type is asked about once a schema, not once
   * a path of alternatives down to it.
   */
  private readonly answered = new WeakMap<object, Map<unknown, string[]>>();

  private readonly strictNumbers: boolean;
  private readonly ignoreUpperBound?: ReadonlySet<string>;

  constructor(
    readonly defs: ManifestDefinitions,
    options?: {
      readonly strictNumbers?: boolean;
      readonly ignoreUpperBound?: ReadonlySet<string>;
    },
  ) {
    this.strictNumbers = options?.strictNumbers === true;
    this.ignoreUpperBound = options?.ignoreUpperBound;
  }

  /**
   * What holds of `value` at `path` under `schema`: its own parts, and those
   * of the alternative it was meant as ({@link meantAs}), whatever else is
   * wrong with the value.
   */
  partsAt(
    value: ToolJsonValue,
    schema: unknown,
    path: string,
    met: Set<string> = new Set(),
    beside: readonly SchemaPart[] = [],
  ): SchemaPart[] {
    const parts = schemaPartsOf(schema, this.defs, met);
    const place = [...beside, ...parts];
    const taken = parts
      .flatMap(part => [part.anyOf, part.oneOf])
      .flatMap(branches => {
        const meant = Array.isArray(branches)
          ? this.meantAs(value, branches, path, met, place)
          : undefined;
        return this.partsAt(value, meant?.branch, path, new Set(met), place);
      });
    return [...parts, ...taken];
  }

  /** Whether the service computes what stands under `schema`, and reads nothing into it. */
  computes(schema: unknown): boolean {
    return isComputed(schema, this.defs);
  }

  /** The issues of `value` at `path`, a place of its own under `schema`. */
  issuesAt(value: ToolJsonValue, schema: unknown, path: string): string[] {
    if (value === null || typeof value !== 'object') {
      return this.issuesOf(value, schema, path, new Set());
    }
    const answers = this.answered.get(value) ?? new Map<unknown, string[]>();
    this.answered.set(value, answers);
    const known = answers.get(schema);
    if (known) return known;
    const issues = this.issuesOf(value, schema, path, new Set());
    answers.set(schema, issues);
    return issues;
  }

  /** @param beside - What holds of `value` beside `schema`, one of its alternatives */
  private issuesOf(
    value: ToolJsonValue,
    schema: unknown,
    path: string,
    met: Set<string>,
    beside: readonly SchemaPart[] = [],
  ): string[] {
    const parts = schemaPartsOf(schema, this.defs, met);
    const kind = parts.flatMap(
      part => kindIssue(value, part, path, this.strictNumbers) ?? [],
    );
    if (kind.length > 0) return kind;
    return [
      ...parts.flatMap(part =>
        boundIssues(value, part, path, this.ignoreUpperBound),
      ),
      ...parts.flatMap(part =>
        [part.anyOf, part.oneOf].flatMap(branches =>
          Array.isArray(branches)
            ? this.alternativeIssues(value, branches, path, met, [
                ...beside,
                ...parts,
              ])
            : [],
        ),
      ),
      ...(Array.isArray(value)
        ? parts.flatMap(part => this.itemIssues(value, part, path))
        : isPlainObject(value)
          ? this.objectIssues(value, parts, path, beside)
          : []),
    ];
  }

  /**
   * None when `value` may be one of `branches`; that it may be several is
   * the service's to refuse, since a branch may differ in what this reader
   * does not judge. The issues are those of the branch it was meant as.
   */
  private alternativeIssues(
    value: ToolJsonValue,
    branches: readonly unknown[],
    path: string,
    met: ReadonlySet<string>,
    beside: readonly SchemaPart[],
  ): string[] {
    const meant = this.meantAs(value, branches, path, met, beside);
    if (!meant || meant.of === 1) return meant?.issues ?? [];
    return [
      `${named(path)} is none of the ${meant.of} shapes it may be; of the closest: ${meant.issues.join(' ')}`,
    ];
  }

  /**
   * The one of `branches` that `value` was meant as, with its issues: the
   * first that has none; or else the closest of those it does not differ from
   * in kind, or of all, `null` aside; `of` is how many it was chosen from.
   */
  private meantAs(
    value: ToolJsonValue,
    branches: readonly unknown[],
    path: string,
    met: ReadonlySet<string>,
    beside: readonly SchemaPart[],
  ): { branch: unknown; issues: string[]; of: number } | undefined {
    const meant: { branch: unknown; issues: string[] }[] = [];
    const others: typeof meant = [];
    for (const branch of branches) {
      const issues = this.issuesOf(value, branch, path, new Set(met), beside);
      if (issues.length === 0) return { branch, issues, of: 1 };
      const parts = schemaPartsOf(branch, this.defs);
      if (parts.some(part => part.type === 'null')) continue;
      (parts.some(part => isAnother(value, part)) ? others : meant).push({
        branch,
        issues,
      });
    }
    const answers = meant.length > 0 ? meant : others;
    if (answers.length === 0) return undefined;
    const closest = answers.reduce((best, each) =>
      each.issues.length < best.issues.length ? each : best,
    );
    return { ...closest, of: answers.length };
  }

  private itemIssues(
    value: readonly ToolJsonValue[],
    part: SchemaPart,
    path: string,
  ): string[] {
    const positions: readonly unknown[] = Array.isArray(part.prefixItems)
      ? part.prefixItems
      : [];
    return value.flatMap((item, index) =>
      this.issuesAt(
        item,
        index < positions.length ? positions[index] : part.items,
        `${path}[${index}]`,
      ),
    );
  }

  /** The object is one whatever its parts: a name any of them has is a name it has. */
  private objectIssues(
    value: ToolJsonObject,
    parts: readonly SchemaPart[],
    path: string,
    beside: readonly SchemaPart[],
  ): string[] {
    const at = (name: string) => (path ? `${path}.${name}` : name);
    const place = [...beside, ...parts];
    const properties = new Map<string, unknown[]>();
    const required = new Set<string>();
    for (const part of parts) {
      if (isPlainObject(part.properties)) {
        for (const [name, schema] of Object.entries(part.properties)) {
          properties.set(name, [...(properties.get(name) ?? []), schema]);
        }
      }
      for (const name of requiredOf(part, place, this.defs)) {
        if (typeof name === 'string') required.add(name);
      }
    }

    const issues: string[] = [];
    for (const name of required) {
      if (ownValue(value, name) === undefined) {
        issues.push(`Missing required property "${at(name)}".`);
      }
    }
    const namesKnown = parts.every(part => this.saysItsNames(part));
    const others = parts.map(part => part.additionalProperties);
    for (const [name, entry] of Object.entries(value)) {
      // What a map's key may be: its name, not what it holds.
      for (const { propertyNames } of parts) {
        issues.push(...this.issuesAt(name, propertyNames, `${at(name)}{key}`));
      }
      const schemas = properties.get(name);
      if (schemas) {
        for (const schema of schemas) {
          // What a class computes the service does not read: a type id it
          // computes is judged by the constant beside it.
          if (isComputed(schema, this.defs)) continue;
          issues.push(...this.issuesAt(entry, schema, at(name)));
        }
      } else if (namesKnown && others.includes(false)) {
        issues.push(unknownProperty(at(name), [...properties.keys()]));
      } else if (namesKnown) {
        for (const schema of others) {
          issues.push(...this.issuesAt(entry, schema, at(name)));
        }
      }
    }
    return issues;
  }

  /** Whether every name `part` allows stands in its `properties`, as far as it is read. */
  private saysItsNames(part: SchemaPart): boolean {
    if (['anyOf', 'oneOf', 'patternProperties'].some(key => part[key])) {
      return false;
    }
    if (part.$ref === undefined) return true;
    const key = definitionKeyOf(part);
    return key !== undefined && hasOwnKey(this.defs, key);
  }
}

/** That `value` is another kind of value than `part` takes, or none of its values. */
export function kindIssue(
  value: ToolJsonValue,
  part: SchemaPart,
  path: string,
  strictNumbers = false,
): string | undefined {
  if (
    Array.isArray(part.enum) &&
    !part.enum.some(option => isSameValue(value, option))
  ) {
    return `${named(path)} must be one of: ${part.enum.map(String).join(', ')}.`;
  }
  if (part.const !== undefined && !isSameValue(value, part.const)) {
    return `${named(path)} must be ${JSON.stringify(part.const)}.`;
  }
  const types = (Array.isArray(part.type) ? part.type : [part.type]).filter(
    (type): type is string => typeof type === 'string',
  );
  const format = typeof part.format === 'string' ? part.format : undefined;
  return types.length === 0 ||
    types.some(type => matchesJsonType(value, type, format, strictNumbers))
    ? undefined
    : `${named(path)} has invalid type; expected ${types.join(' | ')}.`;
}

/**
 * Whether `part` tells `value` to be something else: by its type or values,
 * or by the constant it writes under a name or at a position, which is how a
 * sealed type names its subtypes.
 */
function isAnother(value: ToolJsonValue, part: SchemaPart): boolean {
  if (kindIssue(value, part, '') !== undefined) return true;
  const { properties, prefixItems } = part;
  const held: [ToolJsonValue | undefined, unknown][] =
    Array.isArray(value) && Array.isArray(prefixItems)
      ? prefixItems.map((schema, index) => [value[index], schema])
      : isPlainObject(value) && isPlainObject(properties)
        ? Object.entries(properties).map(([name, schema]) => [
            ownValue(value, name),
            schema,
          ])
        : [];
  return held.some(
    ([member, schema]) =>
      isPlainObject(schema) &&
      schema.const !== undefined &&
      (member === undefined || !isSameValue(member, schema.const)),
  );
}

/** An exact number is sent as text, and stands for the number it writes. */
function isSameValue(value: ToolJsonValue, option: unknown): boolean {
  return typeof value === 'string' && typeof option === 'number'
    ? Number(value) === option
    : stableFingerprint(value) === stableFingerprint(option);
}

function boundIssues(
  value: ToolJsonValue,
  part: SchemaPart,
  path: string,
  ignoreUpperBound?: ReadonlySet<string>,
): string[] {
  const measure = measureOf(numberOf(value, part) ?? value);
  if (!measure) return [];
  const [least, rawMost] = [part[measure.least], part[measure.most]].map(
    bound =>
      typeof bound === 'number' || typeof bound === 'string'
        ? bound
        : undefined,
  );
  const most = ignoreUpperBound?.has(path) ? undefined : rawMost;
  return [
    ...(least !== undefined && measure.size < Number(least)
      ? [`${named(path)} ${measure.say('least', least)}.`]
      : []),
    ...(most !== undefined && measure.size > Number(most)
      ? [`${named(path)} ${measure.say('most', most)}.`]
      : []),
  ];
}

/**
 * The number the digits `value` stand for under `part`, by its double: no
 * value within a bound is past it so. A bound a double does not hold comes as
 * its digits from a Manifest the tools read.
 */
function numberOf(value: ToolJsonValue, part: SchemaPart): number | undefined {
  const types = Array.isArray(part.type) ? part.type : [part.type];
  return typeof value === 'string' &&
    !types.includes('string') &&
    types.some(type => isNumberText(value, type))
    ? Number(value)
    : undefined;
}

/** What of `value` the dialect bounds, by which keywords, and how a bound reads. */
function measureOf(value: ToolJsonValue):
  | {
      readonly least: string;
      readonly most: string;
      readonly size: number;
      readonly say: (end: 'least' | 'most', bound: number | string) => string;
    }
  | undefined {
  if (typeof value === 'string') {
    return {
      least: 'minLength',
      most: 'maxLength',
      size: value.length,
      say: (end, bound) => `length must be at ${end} ${bound}`,
    };
  }
  if (typeof value === 'number') {
    return {
      least: 'minimum',
      most: 'maximum',
      size: value,
      say: (end, bound) => `must be ${end === 'least' ? '>=' : '<='} ${bound}`,
    };
  }
  if (Array.isArray(value)) {
    return {
      least: 'minItems',
      most: 'maxItems',
      size: value.length,
      say: (end, bound) => `must have at ${end} ${bound} items`,
    };
  }
  return undefined;
}

function named(path: string): string {
  return path === '' ? 'The body' : `Field "${path}"`;
}

function unknownProperty(path: string, allowed: readonly string[]): string {
  const suffix =
    allowed.length > 0
      ? ` Allowed properties: ${formatBoundedList(allowed)}.`
      : '';
  return `Unknown property "${path}" is not allowed.${suffix}`;
}

/**
 * How the text of a number of each type is spelled: as JSON writes one, with
 * an exponent as well, which is how a service writes a small decimal
 * (`1E-7`); for an integer its digits alone, all a service reads as one.
 */
const NUMBER_TEXTS: Readonly<Record<string, RegExp>> = {
  integer: /^-?(?:0|[1-9]\d*)$/,
  number: /^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/,
};

/** Whether `text` spells a number of `type`; of another type it spells none. */
export function isNumberText(text: string, type: unknown): boolean {
  return NUMBER_TEXTS[String(type)]?.test(text) ?? false;
}

function matchesJsonType(
  value: ToolJsonValue,
  expected: string,
  format: string | undefined,
  strictNumbers = false,
): boolean {
  // Its digits stand for an integer without a format too: nothing bounds it.
  const digits =
    !strictNumbers &&
    (format === undefined
      ? expected === 'integer'
      : EXACT_NUMBER_FORMATS.has(format));
  switch (expected) {
    case 'null':
      return value === null;
    case 'string':
    case 'boolean':
      return typeof value === expected;
    case 'array':
      return Array.isArray(value);
    case 'object':
      return isPlainObject(value);
    case 'integer':
      return typeof value === 'string'
        ? digits && isNumberText(value, expected)
        : Number.isInteger(value);
    case 'number':
      return typeof value === 'string'
        ? digits && isNumberText(value, expected)
        : Number.isFinite(value);
    default:
      return true;
  }
}
