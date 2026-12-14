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
  pascalCase,
  resolvePropertyName,
  toTypeIdentifier,
} from '../naming/naming';
import { type JsonSchema, isObject, schemaKey, typesOf } from './document';
import type { PropertyModel } from './model';
import { errorConstantName } from './names';
import { TEXT_NUMBER_FORMATS } from './textNumbers';
import { compound, doc, join, literal } from './typeText';
import { declaredNames, isWriteOnly, writeOnlyNames } from './writeOnly';

/**
 * JSON Schema keywords that hold literal JSON values, never subschemas
 * (`src/openapi/references.ts`, `SchemaWalk.kt`, #8727).
 */
const SCHEMA_VALUE_KEYS: ReadonlySet<string> = new Set([
  'const',
  'enum',
  'default',
  'examples',
  'example',
  'dependentRequired',
]);

/**
 * JSON Schema keywords whose object maps arbitrary names — including names
 * spelled like `const`, `enum`, `default` or `$ref` — to subschemas
 * (`src/openapi/references.ts`, `SchemaWalk.kt`, #8727).
 */
const SCHEMA_NAMED_MAP_KEYS: ReadonlySet<string> = new Set([
  'properties',
  'patternProperties',
  'dependentSchemas',
  'dependencies',
  '$defs',
  'definitions',
]);

function holdsSchemaValues(keyword: string): boolean {
  return SCHEMA_VALUE_KEYS.has(keyword) || keyword.startsWith('x-wow-');
}

/**
 * Subschema children directly below `keyword` of a schema object: none for
 * value-holding keywords, each map entry's value for named schema maps, and
 * `[value]` otherwise.
 */
function schemaChildren(keyword: string, value: unknown): unknown[] {
  if (holdsSchemaValues(keyword)) return [];
  if (SCHEMA_NAMED_MAP_KEYS.has(keyword) && isObject(value)) {
    return Object.values(value);
  }
  return [value];
}

/** A property name a query path takes as a segment, as Kotlin's `QueryFieldNames.isSegment`. */
const SEGMENT = /^[A-Za-z_][A-Za-z0-9_-]*$/;

/**
 * Where a type is written: `output`, what the service writes (a state, an
 * event, an answer), or `input`, what a caller sends (a command's body, a
 * route's request). A read-only property, a computed one the service writes
 * and never reads back, is required where the schema says in an output and
 * never in an input, at any depth: it may be handed back, never has to be.
 * `read` is what a read answers (a state, an event's body, a route's
 * answer): an output without its write-only properties, which the service
 * takes and never gives back, at any depth (#9007).
 */
export type Position = 'output' | 'input' | 'read';

/**
 * Turns the schemas of a Manifest into types: names for `$defs` keys and
 * type text for any schema.
 */
export class SchemaTypes {
  readonly names = new Map<string, string>();
  /** The input types' names, of the keys whose input differs from their output ([nameInputs]). */
  readonly inputNames = new Map<string, string>();
  /** The read types' names, of the keys a caller sends whose read differs from what is sent ([nameReads]). */
  readonly readNames = new Map<string, string>();
  readonly warnings: string[] = [];

  constructor(readonly defs: Readonly<Record<string, JsonSchema>>) {}

  /** Whether each key reaches itself through its references, as `recursive` answered it. */
  private readonly recursion = new Map<string, boolean>();

  /**
   * Whether `key` is a parameterized type's, such as
   * `java.util.Map(java.lang.String,java.lang.Object)`, written in place
   * (`Record<string, unknown>`) and never declared. A parameterized type
   * that refers to itself (`a.Node(java.lang.String)` whose children are
   * `a.Node(java.lang.String)`) is declared instead, as a recursive plain
   * type is: written in place, it would never end.
   */
  inlined(key: string): boolean {
    return key.includes('(') && !this.recursive(key);
  }

  /** Whether the schema of `key` reaches `key` again through its references. */
  private recursive(key: string): boolean {
    let answer = this.recursion.get(key);
    if (answer === undefined) {
      const schema = this.schemaOf(key);
      answer =
        schema !== undefined &&
        this.closure(this.references(schema)).includes(key);
      this.recursion.set(key, answer);
    }
    return answer;
  }

  /**
   * Names each key after its simple name (or `preferredNames` when given, e.g. `<Aggregate>State` for an aggregate
   * state keyed by `<context>.<aggregate>`), qualified as far as needed to be unique and not `reserved`.
   */
  name(
    keys: readonly string[],
    reserved: ReadonlySet<string>,
    preferredNames?: ReadonlyMap<string, string>,
  ): void {
    const pending = new Set(keys);
    for (let depth = 0; pending.size > 0; depth++) {
      const byName = new Map<string, string[]>();
      for (const key of pending.keys()) {
        // A parameterized key is named by its class, then `Of` and its arguments' names.
        const open = key.indexOf('(');
        const segments = (open < 0 ? key : key.slice(0, open)).split('.');
        const preferred = preferredNames?.get(key);
        const simple =
          preferred !== undefined
            ? [preferred]
            : segments[segments.length - 1].split('$');
        const qualifier = segments.slice(
          Math.max(0, segments.length - 1 - depth),
          segments.length - 1,
        );
        const name = toTypeIdentifier(
          [...qualifier, ...simple, ...argumentParts(key)].map(part =>
            /^[a-z]/.test(part) ? pascalCase(part) : part,
          ),
        );
        byName.set(name, [...(byName.get(name) ?? []), key]);
      }
      const taken = new Set([...reserved, ...this.names.values()]);
      for (const [name, owners] of byName) {
        // A key whose packages are used up takes the name, numbered when it
        // is taken; the others take it alone, or qualify one package more.
        const exhausted = owners.filter(key => packagesOf(key) <= depth);
        const assigned =
          owners.length === 1 && !taken.has(name) ? owners : exhausted;
        for (const key of assigned) {
          let unique = name;
          for (let index = 2; taken.has(unique); index++) {
            unique = `${name}${index}`;
          }
          taken.add(unique);
          this.names.set(key, unique);
          pending.delete(key);
        }
      }
    }
  }

  /**
   * Names the input type of each of `keys` `<Name>Input`, numbered when the
   * name is taken: by a type of `$defs`, an input named before or `reserved`.
   */
  nameInputs(keys: readonly string[], reserved: ReadonlySet<string>): void {
    const taken = new Set([...reserved, ...this.names.values()]);
    for (const key of keys) {
      const name = `${this.names.get(key)}Input`;
      let unique = name;
      for (let index = 2; taken.has(unique); index++) {
        unique = `${name}${index}`;
      }
      taken.add(unique);
      this.inputNames.set(key, unique);
    }
  }

  /**
   * Names the read type of each of `keys` `<Name>Read`, numbered when the
   * name is taken: by a type of `$defs`, an input, a read named before or
   * `reserved`.
   */
  nameReads(keys: readonly string[], reserved: ReadonlySet<string>): void {
    const taken = new Set([
      ...reserved,
      ...this.names.values(),
      ...this.inputNames.values(),
    ]);
    for (const key of keys) {
      const name = `${this.names.get(key)}Read`;
      let unique = name;
      for (let index = 2; taken.has(unique); index++) {
        unique = `${name}${index}`;
      }
      taken.add(unique);
      this.readNames.set(key, unique);
    }
  }

  /**
   * Of `keys`, those whose input type differs from their output type: the
   * keys whose schema holds a read-only property, in itself or through the
   * keys it refers to.
   */
  inputsOf(keys: Iterable<string>): string[] {
    return this.holding(keys, schema => readOnlyWithin(schema));
  }

  /**
   * Of `keys`, those whose read type differs from their output type: the
   * keys whose schema holds a write-only property, in itself or through the
   * keys it refers to.
   */
  readsOf(keys: Iterable<string>): string[] {
    return this.holding(keys, schema => this.writeOnlyWithin(schema));
  }

  /** Of `keys`, those whose schema `holds`, in itself or through the keys it refers to. */
  private holding(
    keys: Iterable<string>,
    holds: (schema: unknown) => boolean,
  ): string[] {
    const holding = new Set(
      Object.keys(this.defs).filter(key => holds(this.schemaOf(key))),
    );
    for (let grown = true; grown;) {
      grown = false;
      for (const key of Object.keys(this.defs)) {
        if (holding.has(key)) continue;
        if (
          [...this.references(this.schemaOf(key))].some(ref => holding.has(ref))
        ) {
          holding.add(key);
          grown = true;
        }
      }
    }
    return [...keys].filter(key => holding.has(key));
  }

  /** The schema of a key, or undefined with a warning. */
  schemaOf(key: string): JsonSchema | undefined {
    const schema = this.defs[key];
    return isObject(schema) ? schema : undefined;
  }

  /** The schema a reference resolves to, through `$ref`s. */
  resolve(schema: JsonSchema, seen = new Set<string>()): JsonSchema {
    const ref = schema.$ref;
    if (typeof ref !== 'string') return schema;
    const key = schemaKey(ref);
    if (key === undefined || seen.has(key)) return schema;
    const target = this.schemaOf(key);
    return target ? this.resolve(target, new Set([...seen, key])) : schema;
  }

  /** The keys a schema refers to, directly. */
  references(schema: unknown, into: Set<string> = new Set()): Set<string> {
    if (Array.isArray(schema)) {
      schema.forEach(item => this.references(item, into));
    } else if (isObject(schema)) {
      for (const [member, value] of Object.entries(schema)) {
        if (member === '$ref') {
          if (typeof value === 'string') {
            const key = schemaKey(value);
            if (key !== undefined) into.add(key);
          }
        } else {
          for (const child of schemaChildren(member, value)) {
            this.references(child, into);
          }
        }
      }
    }
    return into;
  }

  /** The keys a schema refers to by name: an inlined key's own, in its place. */
  namedReferences(schema: unknown): Set<string> {
    const named = new Set<string>();
    for (const key of this.references(schema)) {
      const target = this.schemaOf(key);
      if (target !== undefined && this.inlined(key)) {
        this.namedReferences(target).forEach(inner => named.add(inner));
      } else {
        named.add(key);
      }
    }
    return named;
  }

  /** Every key reachable from `roots`. */
  closure(roots: Iterable<string>): string[] {
    const reached = new Set<string>();
    const pending = [...roots];
    while (pending.length > 0) {
      const key = pending.pop()!;
      if (reached.has(key)) continue;
      reached.add(key);
      const schema = this.schemaOf(key);
      if (schema) pending.push(...this.references(schema));
    }
    return [...reached];
  }

  /** The name a type at `position` refers to `key` by: its input's, its read's or its own. */
  nameAt(key: string, position: Position): string | undefined {
    return (
      (position === 'input'
        ? this.inputNames.get(key)
        : position === 'read'
          ? this.readNames.get(key)
          : undefined) ?? this.names.get(key)
    );
  }

  /** The type of a reference to `key`, at `position`. */
  refType(key: string, where: string, position: Position = 'output'): string {
    const schema = this.schemaOf(key);
    if (schema !== undefined && this.inlined(key)) {
      return this.type(schema, where, position);
    }
    const name = this.nameAt(key, position);
    if (name !== undefined && this.schemaOf(key)) return name;
    this.warnings.push(
      `${where} refers to the schema ${key}, which the Manifest's $defs does not hold; it is typed as unknown.`,
    );
    return 'unknown';
  }

  /**
   * The type text of a schema, at `position`: what each of its keywords says
   * of a value at once, its reference, its own keywords beside it (a
   * subtype's discriminator beside the reference to its class, a class's own
   * properties beside the `allOf` parts of its unwrapped members), every part
   * of an `allOf` and one alternative of each union.
   *
   * At `read`, the parts of one object (its own keywords, its reference and
   * its `allOf` parts, `within` those of the object it is a part of) leave
   * out every name one of them marks write-only.
   */
  type(
    schema: unknown,
    where: string,
    position: Position = 'output',
    within?: ReadonlySet<string>,
  ): string {
    if (schema === true || schema === undefined) return 'unknown';
    if (schema === false) return 'never';
    if (!isObject(schema)) return 'unknown';
    // Undefined when nothing is removed, so a schema of no write-only
    // property is typed at `read` as at `output`, byte for byte.
    const marked =
      position === 'read'
        ? new Set([...(within ?? []), ...this.writeOnlyNames(schema)])
        : undefined;
    const removed =
      marked !== undefined && marked.size > 0 ? marked : undefined;
    const key =
      typeof schema.$ref === 'string' ? schemaKey(schema.$ref) : undefined;
    const reference =
      key === undefined
        ? []
        : [this.referenceType(key, where, position, removed)];
    const compositions: string[] = [];
    for (const [member, separator] of [
      ['oneOf', ' | '],
      ['anyOf', ' | '],
      ['allOf', ' & '],
    ] as const) {
      const options = schema[member];
      if (Array.isArray(options) && options.length > 0) {
        const types = options.map(option =>
          this.type(
            option,
            where,
            position,
            member === 'allOf' ? removed : undefined,
          ),
        );
        // At `read`, a part left with nothing to say is no part.
        const parts =
          member === 'allOf' && removed !== undefined
            ? types.filter(type => type !== 'unknown')
            : types;
        if (parts.length > 0) compositions.push(join(parts, separator));
      }
    }
    const own = this.ownType(
      schema,
      where,
      position,
      schema.$ref !== undefined ||
        compositions.length > 0 ||
        within !== undefined,
      removed,
    );
    // The reference first, then the keywords beside it, then the compositions.
    const parts = [
      ...reference,
      ...(own === undefined ? [] : [own]),
      ...compositions,
    ].filter(part => part !== 'unknown');
    if (parts.length > 0) return join(parts, ' & ');
    // An object whose every part no read answers is read empty; as a part of
    // another object, it says nothing.
    if (removed === undefined || within !== undefined) return 'unknown';
    return `Record<string, ${this.additional(schema, where, position) ?? 'never'}>`;
  }

  /**
   * The type of a reference to `key` that is a part of an object: at `read`,
   * without the names another part marks write-only and `key` declares
   * plain (`globalThis.Omit<Base, 'x'>`), since no read answers them.
   */
  private referenceType(
    key: string,
    where: string,
    position: Position,
    removed: ReadonlySet<string> | undefined,
  ): string {
    const type = this.refType(key, where, position);
    if (removed === undefined) return type;
    const target = this.schemaOf(key);
    if (target === undefined) return type;
    // A parameterized part, written in place, is a part like any other.
    if (this.inlined(key)) return this.type(target, where, position, removed);
    const own = writeOnlyNames(target, this.definitionOf, new Set([key]));
    const declared = declaredNames(target, this.definitionOf, new Set([key]));
    const omitted = [...removed]
      .filter(name => declared.has(name) && !own.has(name))
      .sort();
    if (omitted.length === 0) return type;
    return `globalThis.Omit<${type}, ${join(omitted.map(literal), ' | ')}>`;
  }

  /** Resolves a `$defs` key to its schema, for the write-only marks. */
  private readonly definitionOf = (key: string): JsonSchema | undefined =>
    this.schemaOf(key);

  /** The names of an object that a part of it marks write-only ([writeOnlyNames]). */
  writeOnlyNames(schema: unknown): Set<string> {
    return writeOnlyNames(schema, this.definitionOf);
  }

  /** Whether a schema holds a write-only property anywhere within it, its references not followed. */
  private writeOnlyWithin(schema: unknown): boolean {
    if (Array.isArray(schema)) {
      return schema.some(item => this.writeOnlyWithin(item));
    }
    if (!isObject(schema)) return false;
    if (
      isObject(schema.properties) &&
      Object.values(schema.properties).some(property =>
        isWriteOnly(property, this.definitionOf),
      )
    ) {
      return true;
    }
    return Object.entries(schema).some(
      ([member, value]) =>
        member !== '$ref' &&
        schemaChildren(member, value).some(child =>
          this.writeOnlyWithin(child),
        ),
    );
  }

  /**
   * The type a schema's own keywords give, its reference and compositions
   * aside: its constant, its enumeration, its types or its properties;
   * undefined when they give none. `type: object` alone, `beside` a
   * reference or a composition, says nothing they do not.
   */
  private ownType(
    schema: JsonSchema,
    where: string,
    position: Position,
    beside: boolean,
    removed?: ReadonlySet<string>,
  ): string | undefined {
    if ('const' in schema) return literal(schema.const);
    if (Array.isArray(schema.enum)) {
      return schema.enum.length === 0
        ? 'never'
        : join(schema.enum.map(literal), ' | ');
    }
    const types = typesOf(schema);
    // A part of an object whose every property no read answers says nothing.
    if (
      beside &&
      removed !== undefined &&
      isObject(schema.properties) &&
      Object.keys(schema.properties).length > 0 &&
      Object.keys(schema.properties).every(name => removed.has(name)) &&
      schema.additionalProperties === undefined &&
      (types.length === 0 || (types.length === 1 && types[0] === 'object'))
    ) {
      return undefined;
    }
    if (types.length === 0) {
      return isObject(schema.properties)
        ? this.objectType(schema, where, position, removed)
        : undefined;
    }
    if (
      beside &&
      types.length === 1 &&
      types[0] === 'object' &&
      !isObject(schema.properties) &&
      schema.additionalProperties === undefined
    ) {
      return undefined;
    }
    return join(
      types.map(type => this.primitive(type, schema, where, position, removed)),
      ' | ',
    );
  }

  private primitive(
    type: string,
    schema: JsonSchema,
    where: string,
    position: Position,
    removed?: ReadonlySet<string>,
  ): string {
    switch (type) {
      case 'string':
        return 'string';
      case 'integer':
      case 'number':
        return typeof schema.format === 'string' &&
          TEXT_NUMBER_FORMATS.has(schema.format)
          ? 'string'
          : 'number';
      case 'boolean':
        return 'boolean';
      case 'null':
        return 'null';
      case 'array': {
        if (Array.isArray(schema.prefixItems)) {
          return this.tuple(schema.prefixItems, schema, where, position);
        }
        const item =
          schema.items === undefined
            ? 'unknown'
            : this.type(schema.items, where, position);
        return compound(item) ? `(${item})[]` : `${item}[]`;
      }
      case 'object':
        return this.objectType(schema, where, position, removed);
      default:
        return 'unknown';
    }
  }

  /**
   * A tuple: an item of each of `positions` (`prefixItems`) in its place,
   * then as many more as the array holds of its `items`, of any value where
   * it has no `items` and none where its `items` is `false`, as JSON Schema
   * reads them. A `WRAPPER_ARRAY` type id and its value are one.
   */
  private tuple(
    positions: readonly unknown[],
    schema: JsonSchema,
    where: string,
    position: Position,
  ): string {
    const items = positions.map(item => this.type(item, where, position));
    if (schema.items !== false) {
      const rest =
        schema.items === undefined
          ? 'unknown'
          : this.type(schema.items, where, position);
      items.push(`...${compound(rest) ? `(${rest})` : rest}[]`);
    }
    return `[${items.join(', ')}]`;
  }

  /** An inline object type. */
  private objectType(
    schema: JsonSchema,
    where: string,
    position: Position,
    removed?: ReadonlySet<string>,
  ): string {
    const properties = this.properties(schema, where, position, removed);
    const extra = this.additional(schema, where, position);
    if (properties.length === 0) {
      // An object whose every property no read answers is read empty.
      const emptied =
        isObject(schema.properties) &&
        Object.keys(schema.properties).length > 0;
      return `Record<string, ${extra ?? (emptied ? 'never' : 'unknown')}>`;
    }
    const comments = properties.map(property =>
      doc([property.title, property.description]),
    );
    const multiline = properties.some(
      (property, index) =>
        comments[index] !== '' || property.type.includes('\n'),
    );
    if (!multiline) {
      const members = properties.map(
        property =>
          `${property.readonly ? 'readonly ' : ''}${property.name}${property.optional ? '?' : ''}: ${property.type}`,
      );
      // A typed index signature would have to admit every property's type.
      if (extra !== undefined) members.push('[key: string]: unknown');
      return `{ ${members.join('; ')} }`;
    }
    const members = properties.map((property, index) => {
      const declaration = `${property.readonly ? 'readonly ' : ''}${property.name}${property.optional ? '?' : ''}: ${property.type};`;
      return indentLines(`${comments[index]}${declaration}`, '  ');
    });
    // A typed index signature would have to admit every property's type.
    if (extra !== undefined) members.push('  [key: string]: unknown;');
    return `{\n${members.join('\n')}\n}`;
  }

  /**
   * The words of `schema`: its `title` and `description`, falling back through
   * `$ref`s in `$defs` and the single non-null branch of a nullable union.
   */
  wordsOf(schema: unknown): {
    title?: string;
    description?: string;
  } {
    return wordsOf(schema, key => this.schemaOf(key));
  }

  /**
   * The properties of an object schema at `position`, in their order: at
   * `read`, but those `removed`, by default those a part of it marks
   * write-only.
   */
  properties(
    schema: JsonSchema,
    where: string,
    position: Position = 'output',
    removed: ReadonlySet<string> | undefined = position === 'read'
      ? this.writeOnlyNames(schema)
      : undefined,
  ): PropertyModel[] {
    if (!isObject(schema.properties)) return [];
    const required = this.required(schema, position);
    return Object.entries(schema.properties)
      .filter(([name]) => removed === undefined || !removed.has(name))
      .map(([name, property]) => {
        return {
          name: resolvePropertyName(name),
          type: this.type(property, `${where}.${name}`, position),
          optional: !required.has(name),
          ...(readOnly(property) ? { readonly: true } : {}),
          // The property's own words, falling back to its referenced schema when absent (#8706).
          ...this.wordsOf(property),
        };
      });
  }

  /**
   * The properties an object schema requires at `position`: what `required`
   * lists, but for a read-only property in an input.
   */
  required(schema: JsonSchema, position: Position): Set<string> {
    const listed = Array.isArray(schema.required)
      ? (schema.required as string[])
      : [];
    if (position !== 'input') return new Set(listed);
    const properties = isObject(schema.properties) ? schema.properties : {};
    return new Set(listed.filter(name => !readOnly(properties[name])));
  }

  /** The type of an object's additional properties, if it allows a typed set. */
  additional(
    schema: JsonSchema,
    where: string,
    position: Position = 'output',
  ): string | undefined {
    const extra = schema.additionalProperties;
    if (extra === undefined || extra === false) return undefined;
    return this.type(extra, where, position);
  }

  /** Whether a schema is an object with properties, so it names an interface. */
  isInterface(schema: JsonSchema): boolean {
    const types = typesOf(schema);
    return (
      isObject(schema.properties) &&
      (types.length === 0 || (types.length === 1 && types[0] === 'object')) &&
      schema.$ref === undefined &&
      schema.allOf === undefined &&
      schema.oneOf === undefined &&
      schema.anyOf === undefined
    );
  }

  /**
   * The `state.*` paths of a state schema a query can filter and sort on, as
   * the Kotlin contract's `StateFields.of` walks it: each property whose name
   * a query path takes (`QueryFieldNames.isSegment`: an identifier, `-`
   * allowed) is a path, and the walk descends into an object's properties
   * through `$ref`s, its `allOf` parts (inline or referenced, #9013), the one
   * schema of a nullable alternative (`anyOf`/`oneOf` of it and `null`) and
   * the items of an array, whose elements' fields are named after the array's
   * path (`state.items.productId`), at any depth. A definition already on the
   * path is a leaf, so the walk ends; a path whose constant
   * (`STATE__ITEMS__PRODUCT_ID`) an earlier one took is left out, with what
   * is below it, as Kotlin leaves it out. A write-only property, which no read
   * answers and the query schema leaves out, is no path, nor is anything
   * below it.
   */
  fields(
    schema: unknown,
    prefix: string,
    seen: ReadonlySet<string> = new Set(),
    taken: Set<string> = new Set(),
  ): string[] {
    if (!isObject(schema)) return [];
    const held = nullableAlternative(schema);
    if (held !== undefined) return this.fields(held, prefix, seen, taken);
    if (schema.items !== undefined) {
      return this.fields(schema.items, prefix, seen, taken);
    }
    const parts = this.objectParts(schema, seen);
    const paths: string[] = [];
    const removed = writeOnlyNames(schema, this.definitionOf, seen);
    for (const { part, seen: partSeen } of parts) {
      if (part !== schema) {
        const innerHeld = nullableAlternative(part);
        if (innerHeld !== undefined) {
          paths.push(...this.fields(innerHeld, prefix, partSeen, taken));
          continue;
        }
        if (part.items !== undefined) {
          paths.push(...this.fields(part.items, prefix, partSeen, taken));
          continue;
        }
      }
      if (!isObject(part.properties)) continue;
      for (const [name, property] of Object.entries(part.properties)) {
        if (!SEGMENT.test(name) || removed.has(name)) continue;
        const path = `${prefix}.${name}`;
        const constant = errorConstantName(path);
        if (taken.has(constant)) continue;
        taken.add(constant);
        paths.push(path, ...this.fields(property, path, partSeen, taken));
      }
    }
    return paths;
  }

  /**
   * The parts that make up one object schema: itself, what its `$ref` refers
   * to (unless already in `seen`), and each of its `allOf` parts recursively,
   * preserving declaration order and cycle protection (#9013).
   */
  private objectParts(
    schema: JsonSchema,
    seen: ReadonlySet<string>,
    into: { part: JsonSchema; seen: ReadonlySet<string> }[] = [],
  ): { part: JsonSchema; seen: ReadonlySet<string> }[] {
    into.push({ part: schema, seen });
    if (typeof schema.$ref === 'string') {
      const key = schemaKey(schema.$ref);
      const target = key === undefined ? undefined : this.schemaOf(key);
      if (key !== undefined && target !== undefined && !seen.has(key)) {
        this.objectParts(target, new Set([...seen, key]), into);
      }
    }
    if (Array.isArray(schema.allOf)) {
      for (const branch of schema.allOf) {
        if (isObject(branch)) this.objectParts(branch, seen, into);
      }
    }
    return into;
  }
}

/** How many packages qualify `key`'s class: those of a parameterized key's class, not of its arguments. */
function packagesOf(key: string): number {
  const open = key.indexOf('(');
  return (open < 0 ? key : key.slice(0, open)).split('.').length - 1;
}

/**
 * The parts of a parameterized key's name that follow its class's: `Of`, then
 * each argument's simple name, nested arguments in their place, several
 * joined by `And`, nullability (`?`) left out. `a.Node(java.lang.String)`
 * gives `Of String` (`NodeOfString`), `a.b.Page(a.b.Item)` `Of Item`, and
 * `java.util.Map(java.lang.String,java.util.List(a.Item?))`
 * `Of String And List Of Item` (`MapOfStringAndListOfItem`), so two
 * arguments never read as one nested name; a plain key gives none.
 */
function argumentParts(key: string): string[] {
  const parts: string[] = [];
  let at = key.indexOf('(');
  if (at < 0) return parts;
  /** The arguments in parentheses at `at`, `at` left after the closing one. */
  const typeArguments = (): void => {
    at += 1;
    parts.push('Of');
    for (let first = true; at < key.length && key[at] !== ')';) {
      if (key[at] === ',') {
        at += 1;
        continue;
      }
      if (!first) parts.push('And');
      first = false;
      typeArgument();
    }
    at += 1;
  };
  /** One argument at `at`: its simple name, then its own arguments. */
  const typeArgument = (): void => {
    const start = at;
    while (at < key.length && !'(),?'.includes(key[at])) at += 1;
    parts.push(...key.slice(start, at).trim().split('.').pop()!.split('$'));
    if (key[at] === '(') typeArguments();
    if (key[at] === '?') at += 1;
  };
  typeArguments();
  return parts;
}

/**
 * The one schema of a nullable alternative, `anyOf` (or `oneOf`) of it and
 * `{ type: 'null' }`, as the Kotlin `StateFields` reads it; `undefined` for
 * any other schema.
 */
function nullableAlternative(schema: JsonSchema): unknown {
  const alternatives = schema.anyOf ?? schema.oneOf;
  if (!Array.isArray(alternatives)) return undefined;
  const held = alternatives.filter(
    alternative => !(isObject(alternative) && alternative.type === 'null'),
  );
  return held.length === 1 ? held[0] : undefined;
}

/** Whether a property's schema is read-only: computed, written by the service and never read back. */
/**
 * The words of a schema: its `title` and its `description`, each when it is
 * a string. Any `title` or `description` the schema lacks is taken from the
 * target of its `$ref` (when `resolve` is given, through chained references
 * without looping) and, for a nullable alternative (`anyOf` or `oneOf` of
 * `{ type: 'null' }` and one non-null branch, such as an inline nullable enum
 * or a nullable `$ref`), from the non-null branch (#8185, #8706).
 */
export function wordsOf(
  schema: unknown,
  resolve?: (key: string) => JsonSchema | undefined,
): {
  title?: string;
  description?: string;
} {
  return collectWords(schema, resolve, new Set());
}

function collectWords(
  schema: unknown,
  resolve: ((key: string) => JsonSchema | undefined) | undefined,
  seen: ReadonlySet<string>,
): {
  title?: string;
  description?: string;
} {
  if (!isObject(schema)) return {};
  let title = typeof schema.title === 'string' ? schema.title : undefined;
  let description =
    typeof schema.description === 'string' ? schema.description : undefined;
  if (title !== undefined && description !== undefined) {
    return { title, description };
  }
  if (resolve !== undefined && typeof schema.$ref === 'string') {
    const key = schemaKey(schema.$ref);
    if (key !== undefined && !seen.has(key)) {
      const inner = collectWords(
        resolve(key),
        resolve,
        new Set([...seen, key]),
      );
      title ??= inner.title;
      description ??= inner.description;
    }
  }
  if (title === undefined || description === undefined) {
    const alternatives = schema.anyOf ?? schema.oneOf;
    if (
      Array.isArray(alternatives) &&
      alternatives.some(alt => isObject(alt) && alt.type === 'null')
    ) {
      const inner = collectWords(nullableAlternative(schema), resolve, seen);
      title ??= inner.title;
      description ??= inner.description;
    }
  }
  return {
    ...(title !== undefined ? { title } : {}),
    ...(description !== undefined ? { description } : {}),
  };
}

function indentLines(text: string, prefix: string): string {
  return text
    .split('\n')
    .map(line => `${prefix}${line}`)
    .join('\n');
}

function readOnly(property: unknown): boolean {
  return isObject(property) && property.readOnly === true;
}

/** Whether a schema holds a read-only property anywhere within it, its references not followed. */
function readOnlyWithin(schema: unknown): boolean {
  if (Array.isArray(schema)) return schema.some(readOnlyWithin);
  if (!isObject(schema)) return false;
  if (
    isObject(schema.properties) &&
    Object.values(schema.properties).some(readOnly)
  ) {
    return true;
  }
  return Object.entries(schema).some(
    ([member, value]) =>
      member !== '$ref' && schemaChildren(member, value).some(readOnlyWithin),
  );
}
