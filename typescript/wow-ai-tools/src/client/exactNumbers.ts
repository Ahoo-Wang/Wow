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
  stringifyJson,
  type TextNumbers,
  textNumbersMap,
  textNumbersOr,
} from '@ahoo-wang/wow-client';
import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import { stableFingerprint } from '../core/fingerprint.js';
import { hasOwnKey, setOwnKey } from '../core/ownKeys.js';
import { isPlainObject } from './descriptorValidation.js';
import {
  EXACT_NUMBER_FORMATS,
  type ManifestDefinitions,
  type SchemaPart,
  schemaPartsOf,
} from './manifestSchema.js';
import { isNumberText, kindIssue, SchemaReader } from './schemaIssues.js';

/**
 * The numbers a double may not hold, as a tool sends and reads them: a model
 * writes the digits as text, a JSON number having gone through the host's
 * `JSON.parse`, and a service takes a number. Which text is a number is read
 * from the Manifest's schema along the value itself, so that a union or a
 * recursive type needs no marks of its own.
 */

/** Where a value is in a body: a name or a position a step. */
type Place = readonly (string | number)[];

function typesOf(part: SchemaPart): readonly unknown[] {
  return Array.isArray(part.type) ? part.type : [part.type];
}

/** Whether `part` is of a number whose digits a double may not hold. */
function isExact(part: SchemaPart): boolean {
  return (
    typeof part.format === 'string' &&
    EXACT_NUMBER_FORMATS.has(part.format) &&
    typesOf(part).some(type => type === 'number' || type === 'integer')
  );
}

/**
 * Whether `part` takes an `integer` no format bounds, which only a schema
 * written by hand has: a double may not hold its digits either. An answer's
 * is told by the number itself, not by this.
 */
function isBare(part: SchemaPart): boolean {
  return part.format === undefined && typesOf(part).includes('integer');
}

/** Whether nothing in `parts` says what a value may be. */
function saysNothing(parts: readonly SchemaPart[]): boolean {
  return parts.every(
    ({ type, const: constant, enum: options }) =>
      type === undefined && constant === undefined && options === undefined,
  );
}

/**
 * Whether digits given as text at a place of `part` stand for the number they
 * spell. For an integer without a format they do only where no text may stand
 * (`text`): there they are the text.
 */
export function takesDigits(part: SchemaPart, text: boolean): boolean {
  return isExact(part) || (!text && isBare(part));
}

/** Those of `parts` that digits given as text stand for a number of ({@link takesDigits}). */
function digitsOf(parts: readonly SchemaPart[], text: boolean): SchemaPart[] {
  return parts.filter(part => takesDigits(part, text));
}

function readsText(parts: readonly SchemaPart[]): boolean {
  return parts.some(part => typesOf(part).includes('string'));
}

/** Whether one of `types` may stand under `schemas`, in whichever alternative. */
export function mayBe(
  types: readonly string[],
  schemas: readonly unknown[],
  defs: ManifestDefinitions,
): boolean {
  return schemas
    .flatMap(schema => everyPart(schema, defs, new Set()))
    .flatMap(typesOf)
    .some(type => types.includes(type as string));
}

/** What a {@link walk} finds of the exact numbers of a value. */
interface Found {
  /** The text that stands for one. */
  readonly digits: Place[];
  /** Why the JSON numbers that stand for one and may have lost digits are not sent, by path. */
  readonly rounded: Map<string, string>;
  /** Those of them whose digits, given as text, would be sent as a text. */
  readonly asText: Set<string>;
  /** The text that the schema says is text. */
  readonly texts: Place[];
}

function walk(
  value: ToolJsonValue,
  schemas: readonly unknown[],
  reader: SchemaReader,
  place: Place,
  found: Found,
): Found {
  const parts = schemas.flatMap(schema =>
    reader.partsAt(value, schema, spelled(place)),
  );
  const text = () => mayBe(['string'], schemas, reader.defs);
  if (typeof value === 'string') {
    if (
      digitsOf(parts, text())
        .flatMap(typesOf)
        .some(type => isNumberText(value, type))
    )
      found.digits.push(place);
    else if (
      readsText(parts) &&
      !mayBe(['number', 'integer'], schemas, reader.defs)
    )
      found.texts.push(place);
  } else if (typeof value === 'number') {
    const path = spelled(place);
    const why = exactIssue(value, parts, path, text());
    if (why !== undefined) found.rounded.set(path, why);
    else if (isWide(value) && !schemas.includes(false)) {
      const what = saysNothing(parts)
        ? 'any value'
        : parts.some(isBare)
          ? 'a text or a whole number'
          : undefined;
      if (what !== undefined) {
        found.rounded.set(path, asTextIssue(path, what));
        found.asText.add(path);
      }
    }
  } else if (Array.isArray(value)) {
    value.forEach((item, index) =>
      walk(
        item as ToolJsonValue,
        parts.map(({ prefixItems, items }) =>
          Array.isArray(prefixItems) && index < prefixItems.length
            ? (prefixItems as readonly unknown[])[index]
            : items,
        ),
        reader,
        [...place, index],
        found,
      ),
    );
  } else if (isPlainObject(value)) {
    for (const [name, member] of Object.entries(value as ToolJsonObject)) {
      const declared = parts.flatMap(({ properties }) =>
        isPlainObject(properties) && hasOwnKey(properties, name)
          ? [properties[name]]
          : [],
      );
      // The service reads nothing into what it computes.
      const read = declared.filter(schema => !reader.computes(schema));
      if (declared.length > 0 && read.length === 0) continue;
      walk(
        member,
        read.length > 0 ? read : parts.map(part => part.additionalProperties),
        reader,
        [...place, name],
        found,
      );
    }
  }
  return found;
}

/** `place` as an issue names it: `lines[0].price`. */
function spelled(place: Place): string {
  return place.reduce<string>(
    (path, step) =>
      typeof step === 'number'
        ? `${path}[${step}]`
        : path === ''
          ? step
          : `${path}.${step}`,
    '',
  );
}

/**
 * The text `given`, the host's own marks, marks of `body`. A number they mark
 * that may have lost digits is added to `rounded`, where it is not yet, or is
 * there as one whose digits would be sent as a text: with the mark they are not.
 */
function markedBy(
  given: TextNumbers,
  body: ToolJsonObject,
  { rounded, asText }: Found,
): Place[] {
  const digits: Place[] = [];
  const compare = (value: unknown, sent: unknown, place: Place): void => {
    if (Array.isArray(value)) {
      value.forEach((item, index) =>
        compare(item, (sent as unknown[])[index], [...place, index]),
      );
    } else if (isPlainObject(value)) {
      for (const [name, member] of Object.entries(value))
        compare(member, (sent as Record<string, unknown>)[name], [
          ...place,
          name,
        ]);
    } else if (typeof sent === 'number') {
      const path = spelled(place);
      if (typeof value === 'string') digits.push(place);
      else if (
        !Number.isSafeInteger(value) &&
        (!rounded.has(path) || asText.has(path))
      )
        rounded.set(path, roundedIssue(path, Number.isInteger(value)));
    }
  };
  // Each number stands in as a text, which only a mark sends as a number.
  const texts: unknown = JSON.parse(
    JSON.stringify(body),
    (_name, member: unknown) => (typeof member === 'number' ? '0' : member),
  );
  compare(body, JSON.parse(stringifyJson(texts, given)), []);
  return digits;
}

/**
 * The marks that send the text at each of `places` as the number it spells.
 * Each object's are a map's whose other values are no numbers: a key `*` of
 * the body would mark them all else.
 */
function marksAt(places: readonly Place[]): TextNumbers {
  const none = () =>
    textNumbersMap({}) as unknown as Record<string, TextNumbers>;
  const marks = none();
  for (const place of places) {
    let at = marks;
    place.forEach((step, index) => {
      const name = String(step);
      if (!hasOwnKey(at, name))
        setOwnKey(at, name, index === place.length - 1 ? true : none());
      at = at[name] as Record<string, TextNumbers>;
    });
  }
  return marks;
}

/**
 * The marks `body` is sent with: every text that `schema` reads as an exact
 * number, and those the host's own marks (`given`) name beside them. Refused,
 * in words for the model, are a JSON number where the schema reads an exact
 * one, unless it is a whole number a double holds, and a mark of the host's
 * on what the schema says is text.
 */
export function sentNumbers(
  body: ToolJsonObject,
  schema: unknown,
  defs: ManifestDefinitions,
  given?: TextNumbers,
):
  | { readonly ok: true; readonly marks: TextNumbers }
  | { readonly ok: false; readonly issues: readonly string[] } {
  const found = walk(body, [schema], new SchemaReader(defs), [], {
    digits: [],
    rounded: new Map(),
    asText: new Set(),
    texts: [],
  });
  const refused: string[] = [];
  let marked: Place[] = [];
  if (given !== undefined) {
    try {
      marked = markedBy(given, body, found);
    } catch (error) {
      refused.push(
        `The host marks a value as a number that is none: ${error instanceof Error ? error.message : String(error)}`,
      );
    }
    const texts = new Set(found.texts.map(spelled));
    for (const place of marked.map(spelled)) {
      if (texts.has(place))
        refused.push(
          `The host marks "${place}" as a number, and the Manifest says it is a string.`,
        );
    }
  }
  refused.unshift(...found.rounded.values());
  return refused.length > 0
    ? { ok: false, issues: refused }
    : { ok: true, marks: marksAt([...found.digits, ...marked]) };
}

/** Why the JSON number at `path`, which takes `what`, a whole number or not, is not sent. */
export function roundedIssue(
  path: string,
  whole: boolean,
  what = 'an exact number',
): string {
  return `Field "${path}" takes ${what}: pass its digits as a string, such as "${whole ? '42' : '19.90'}", since a JSON number may have lost some already.`;
}

/**
 * Why the JSON number at `path`, which takes `what`, is not sent where its
 * digits, given as text, would go out as that text.
 */
function asTextIssue(path: string, what: string): string {
  return `Field "${path}" takes ${what}, and a JSON number this wide may have lost digits already. Its digits as a string are sent as a text, not as a number: only marks of the host (bodyNumbers, routeNumbers) send them as one.`;
}

/** Whether `value` is a whole number a double may not have held: it may have been another. */
export function isWide(value: number): boolean {
  return Number.isInteger(value) && !Number.isSafeInteger(value);
}

/**
 * Why the JSON number `value` at `path` is not sent where `parts` read an
 * exact one, unless it is a whole number a double holds. A fraction of an
 * integer has lost nothing: it is of the wrong type, as `schemaIssues` says,
 * also where a text may stand too (`text`). Only for what {@link takesDigits}
 * there are digits the advice.
 */
function exactIssue(
  value: number,
  parts: readonly SchemaPart[],
  path: string,
  text = false,
): string | undefined {
  if (Number.isSafeInteger(value)) return undefined;
  const kind = digitsOf(parts, false)
    .map(part => kindIssue(value, part, path))
    .find(Boolean);
  const wide = digitsOf(parts, text);
  return kind !== undefined || wide.length === 0
    ? kind
    : roundedIssue(path, !wide.flatMap(typesOf).includes('number'));
}

/**
 * Why the whole JSON number `value` at `path`, which takes `what`, is not
 * sent where a double does not hold it: it may have been another, an id's as
 * a rule.
 */
function wideIssue(
  value: number,
  path: string,
  what: string,
): string | undefined {
  return isWide(value) ? roundedIssue(path, true, what) : undefined;
}

/**
 * Why the scalar `value` of the parameter `path` is not sent, if it is a JSON
 * number that may have lost digits: one of an exact number, or a whole one of
 * a text or of what no schema says, which would name another record.
 */
export function parameterIssue(
  value: ToolJsonValue | undefined,
  schema: unknown,
  defs: ManifestDefinitions,
  path: string,
): string | undefined {
  if (typeof value !== 'number') return undefined;
  const parts = schemaPartsOf(schema, defs);
  return (
    exactIssue(value, parts, path) ??
    (readsText(parts)
      ? wideIssue(value, path, 'text')
      : saysNothing(parts)
        ? wideIssue(value, path, 'any value')
        : undefined)
  );
}

/**
 * `body` as it is sent with `marks`, whatever the order of its names, so that
 * a number given as its digits and as itself tells one write (`SentWrites`).
 */
export function sentText(body: ToolJsonObject, marks: TextNumbers): string {
  return stringifyJson(JSON.parse(stableFingerprint(body)), marks);
}

/**
 * The marks an answer of `schema` is read with, so that a number a double may
 * not hold comes as its digits. The alternatives of a union are read
 * together: at worst a number of the one comes as its digits for the other.
 */
export function answerNumbers(
  schema: unknown,
  defs: ManifestDefinitions,
): TextNumbers {
  return marksOf([schema], defs);
}

function marksOf(
  schemas: readonly unknown[],
  defs: ManifestDefinitions,
): TextNumbers {
  const parts = schemas.flatMap(schema => everyPart(schema, defs, new Set()));
  const later = (held: readonly unknown[]) => () => marksOf(held, defs);
  const members: Record<string, TextNumbers> = {};
  const names = new Set(
    parts.flatMap(({ properties }) =>
      isPlainObject(properties) ? Object.keys(properties) : [],
    ),
  );
  for (const name of names)
    setOwnKey(
      members,
      name,
      later(
        parts.flatMap(({ properties }) =>
          isPlainObject(properties) && hasOwnKey(properties, name)
            ? [properties[name]]
            : [],
        ),
      ),
    );
  const items = parts.flatMap(part => [
    ...(Array.isArray(part.prefixItems) ? (part.prefixItems as unknown[]) : []),
    ...(isPlainObject(part.items) ? [part.items] : []),
  ]);
  if (items.length > 0) setOwnKey(members, '*', later(items));
  const values = parts
    .map(part => part.additionalProperties)
    .filter(isPlainObject);
  const marks =
    values.length > 0 ? textNumbersMap(later(values), members) : members;
  return parts.some(isExact) ? textNumbersOr(marks) : marks;
}

/** Every part of `schema`, those of all its alternatives among them. */
function everyPart(
  schema: unknown,
  defs: ManifestDefinitions,
  met: Set<string>,
): SchemaPart[] {
  return schemaPartsOf(schema, defs, met).flatMap(part => [
    part,
    ...[part.anyOf, part.oneOf].flatMap(branches =>
      Array.isArray(branches)
        ? branches.flatMap(branch => everyPart(branch, defs, met))
        : [],
    ),
  ]);
}
