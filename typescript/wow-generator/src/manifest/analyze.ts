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

import { upperSnakeCase } from '../naming/naming';
import { compareNames } from '../naming/order';
import {
  isObject,
  type JsonSchema,
  type ManifestContext,
  type ManifestDocument,
  requiresOf,
  schemaKey,
  typesOf,
} from './document';
import {
  aggregateInputs,
  aggregateReads,
  aggregateModel,
  aggregateRoots,
  routingCommands,
} from './aggregates';
import type { ContextModel, ManifestModel, TypeModel } from './model';
import { checkContexts, checkNames } from './nameRules';
import {
  aggregateTypeName,
  checkGeneratedNames,
  contextDirectory,
  contextTypeName,
  generatedNames,
  memberName,
} from './names';
import { type Position, SchemaTypes, wordsOf } from './schemaTypes';
import { collectEnumWordings } from './enums';
import { mergeEqualTypes } from './equalTypes';
import { knownValues } from './knownValues';
import { serviceRouteModel } from './serviceRoutes';
import { TextNumbers } from './textNumbers';

/**
 * Decides what a Manifest generates: a `types.ts` per bounded context with
 * the types of the schemas its aggregates reach (a schema two contexts reach
 * is declared in the first), `contract.ts` with its error codes and wait
 * helpers, `manifest.ts`, `client.ts`, `routes.ts` when it lists service
 * routes, and for each aggregate its `aggregate.ts`, `commandClient.ts` and
 * `queryClient.ts`.
 *
 * @param manifest - The Manifest
 * @returns The model and the warnings it raised
 */
export function analyzeManifest(document: ManifestDocument): {
  model: ManifestModel;
  warnings: string[];
} {
  checkContexts(document);
  const { manifest: known, warnings: unknown } = knownValues(document);
  checkNames(known);
  checkGeneratedNames(known);
  const stateNames = stateTypeNames(known.contexts);
  const manifest = mergeEqualTypes(known, stateNames);
  const types = new SchemaTypes(manifest.$defs ?? {});
  const contexts = manifest.contexts;
  const reach = new Map<string, string>();
  const contextReach = new Map<string, string[]>();
  for (const context of contexts) {
    const roots = [
      ...(context.aggregates ?? []).flatMap(aggregate =>
        aggregateRoots(aggregate),
      ),
      ...(context.routes ?? []).flatMap(route => [
        ...types.references(route.request),
        ...types.references(route.response),
        ...types.references(route.parameters),
      ]),
    ];
    const closure = types.closure(roots).sort(compareNames);
    contextReach.set(context.name, closure);
    for (const key of closure) {
      if (!reach.has(key)) reach.set(key, context.name);
    }
  }
  const keys = [...reach.keys()].filter(
    key => types.schemaOf(key) && !types.inlined(key),
  );
  const reserved = generatedNames(manifest);
  types.name([...keys].sort(compareNames), reserved, stateNames);
  // A type a caller sends that holds a read-only property, at any depth, is
  // declared again as its input, which leaves that property optional.
  const declared = new Set(keys);
  const inputs = types
    .inputsOf(
      types.closure(contexts.flatMap(context => inputRoots(types, context))),
    )
    .filter(key => declared.has(key))
    .sort(compareNames);
  types.nameInputs(inputs, reserved);
  // A type a read answers leaves out its write-only properties, at any
  // depth (#9007). One no caller sends is declared so under its name; one a
  // caller sends too keeps its name for what is sent, and what a read
  // answers of it is declared again as `<Name>Read`.
  const sent = new Set(
    types.closure(contexts.flatMap(context => inputRoots(types, context))),
  );
  const read = new Set(
    types.closure(contexts.flatMap(context => readRoots(types, context))),
  );
  const reads = types
    .readsOf([...read].filter(key => sent.has(key) && declared.has(key)))
    .sort(compareNames);
  types.nameReads(reads, reserved);

  const bodies = closedBodies(contexts);
  const typeModels: TypeModel[] = [
    ...keys.map(key =>
      typeModel(
        types,
        key,
        `${reach.get(key)}/types.ts`,
        sent.has(key) ? 'output' : 'read',
        bodies,
      ),
    ),
    ...inputs.map(key =>
      typeModel(types, key, `${reach.get(key)}/types.ts`, 'input'),
    ),
    ...reads.map(key =>
      typeModel(types, key, `${reach.get(key)}/types.ts`, 'read', bodies, true),
    ),
  ].sort(
    (left, right) =>
      compareNames(left.file, right.file) ||
      compareNames(left.name, right.name),
  );

  // Each recursive type's marks under a name of its own: two types whose
  // names differ only in case (`ABTree`, `Abtree`) take `aBTreeNumbers` and
  // `abtreeNumbers`, and a name taken still is numbered.
  const markNames = new Map<string, string>();
  const takenMarks = new Set<string>();
  const markName = (key: string): string => {
    const known = markNames.get(key);
    if (known !== undefined) return known;
    const base = `${memberName(types.names.get(key) ?? key)}Numbers`;
    let name = base;
    for (let index = 2; takenMarks.has(name); index += 1) {
      name = `${base}${index}`;
    }
    markNames.set(key, name);
    takenMarks.add(name);
    return name;
  };
  const numbers = new TextNumbers(manifest.$defs ?? {}, key => ({
    name: markName(key),
    file: `${reach.get(key)}/textNumbers.ts`,
  }));
  const contextModels = contexts
    .map(context =>
      contextModel(
        types,
        numbers,
        context,
        (contextReach.get(context.name) ?? []).filter(key => declared.has(key)),
        sent,
      ),
    )
    // Declared once every mark that refers to one is known.
    .map(context => ({
      ...context,
      textNumbers: numbers
        .declarations()
        .filter(
          declared => declared.file === `${context.directory}/textNumbers.ts`,
        ),
    }));
  return {
    model: {
      ...(manifest.service?.name ? { service: manifest.service.name } : {}),
      ...requiresOf(manifest.requires),
      types: typeModels,
      contexts: contextModels,
    },
    warnings: [...new Set([...unknown, ...types.warnings])],
  };
}

/**
 * The names of the states of `contexts` by their keys: an aggregate's state,
 * keyed by its aggregate type (`<context>.<aggregate>`), is `<Aggregate>State`.
 */
function stateTypeNames(
  contexts: readonly ManifestContext[],
): Map<string, string> {
  const names = new Map<string, string>();
  for (const context of contexts) {
    for (const aggregate of context.aggregates ?? []) {
      const key = schemaKey(aggregate.state.schema);
      if (key === `${context.name}.${aggregate.name}`) {
        names.set(key, `${aggregateTypeName(aggregate)}State`);
      }
    }
  }
  return names;
}

/** The keys a caller of `context` sends: its commands' and lifecycle bodies, its routes' requests and parameters. */
function inputRoots(types: SchemaTypes, context: ManifestContext): string[] {
  return [
    ...(context.aggregates ?? []).flatMap(aggregate =>
      aggregateInputs(aggregate),
    ),
    ...(context.routes ?? []).flatMap(route => [
      ...types.references(route.request),
      ...types.references(route.parameters),
    ]),
  ];
}

/**
 * The keys a read of `context` answers: its aggregates' states and events'
 * bodies, its routes' answers.
 */
function readRoots(types: SchemaTypes, context: ManifestContext): string[] {
  return [
    ...(context.aggregates ?? []).flatMap(aggregate =>
      aggregateReads(aggregate),
    ),
    ...(context.routes ?? []).flatMap(route => [
      ...types.references(route.response),
    ]),
  ];
}

/**
 * The type `key` declares at `position`: its name, or its input's or its
 * read's when `again` (`<Name>Input`, `<Name>Read`).
 */
function typeModel(
  types: SchemaTypes,
  key: string,
  file: string,
  position: Position = 'output',
  bodies: ReadonlySet<string> = new Set(),
  again = false,
): TypeModel {
  const schema = types.schemaOf(key)!;
  const output = types.names.get(key)!;
  const name =
    position === 'input'
      ? types.inputNames.get(key)!
      : again
        ? types.readNames.get(key)!
        : output;
  const references = [...types.namedReferences(schema)]
    .map(ref => types.nameAt(ref, position))
    .filter((ref): ref is string => ref !== undefined && ref !== name);
  const base = {
    key,
    name,
    file,
    ...wordsOf(schema),
    ...(position === 'input' ? { inputOf: output } : {}),
    ...(again && position === 'read' ? { readOf: output } : {}),
    references: [...new Set(references)].sort(compareNames),
  };
  // A command's body of no properties, and none besides them, takes no
  // member: the server refuses one it does not declare (`unknown-property`).
  const closed =
    bodies.has(key) &&
    plainObject(schema) &&
    types.properties(schema, key, position).length === 0 &&
    types.additional(schema, key, position) === undefined;
  if (closed) return { ...base, type: 'Record<string, never>' };
  if (types.isInterface(schema)) {
    // A typed index signature would have to admit every property's type.
    const extra = types.additional(schema, key, position);
    const properties = types.properties(schema, key, position);
    // A type whose every property no read answers is read empty; one that
    // declares none is the interface it has always been.
    if (
      position === 'read' &&
      properties.length === 0 &&
      extra === undefined &&
      Object.keys(schema.properties ?? {}).length > 0
    ) {
      return { ...base, type: types.type(schema, key, position) };
    }
    return {
      ...base,
      properties,
      ...(extra === undefined ? {} : { type: 'unknown' }),
    };
  }
  return { ...base, type: types.type(schema, key, position) };
}

/**
 * The keys of the commands' bodies the server holds to their properties: a
 * body of no properties takes no member, as the server refuses one it does
 * not declare (`unknown-property`). A body that names its aggregate
 * (`idProperty`) carries that property whatever its schema lists, so it is
 * not one of them.
 */
function closedBodies(contexts: readonly ManifestContext[]): Set<string> {
  const commands = contexts.flatMap(context =>
    (context.aggregates ?? []).flatMap(aggregate => aggregate.commands ?? []),
  );
  const named = new Set(
    commands
      .filter(command => command.idProperty !== undefined)
      .map(command => schemaKey(command.schema)),
  );
  return new Set(
    commands
      .map(command => schemaKey(command.schema))
      .filter((key): key is string => key !== undefined && !named.has(key)),
  );
}

/**
 * Whether `schema` is an object of its own members: typed `object`, or
 * untyped with `properties`; not a reference, a composition or a union.
 */
function plainObject(schema: JsonSchema): boolean {
  if (
    schema.$ref !== undefined ||
    schema.allOf !== undefined ||
    schema.oneOf !== undefined ||
    schema.anyOf !== undefined
  )
    return false;
  const declared = typesOf(schema);
  return declared.length === 0
    ? isObject(schema.properties)
    : declared.length === 1 && declared[0] === 'object';
}

function contextModel(
  types: SchemaTypes,
  numbers: TextNumbers,
  context: ManifestContext,
  declaredKeys: readonly string[],
  sent: ReadonlySet<string>,
): Omit<ContextModel, 'textNumbers'> {
  return {
    name: context.name,
    ...requiresOf(context.requires),
    ...(context.description ? { description: context.description } : {}),
    typeName: contextTypeName(context),
    constantName: upperSnakeCase(context.name),
    directory: contextDirectory(context),
    errors: (context.errors ?? []).map(error => ({
      code: error.code,
      status: error.status,
      ...(error.description ? { description: error.description } : {}),
    })),
    subscriptions: [
      ...new Set(
        (context.subscriptions ?? []).filter(isWaitHop).map(s => s.name),
      ),
    ].sort(compareNames),
    aggregates: (context.aggregates ?? []).map(aggregate =>
      aggregateModel(types, numbers, context, aggregate),
    ),
    commands: routingCommands(context.commands),
    routes: (context.routes ?? []).map(route =>
      serviceRouteModel(types, numbers, context, route),
    ),
    enums: collectEnumWordings(types, declaredKeys, sent),
  };
}

/**
 * Whether a wait chain can follow [subscription], so a `handled` hop may name
 * it: the Kotlin `SubscriptionManifest.isWaitHop`. A subscription is a hop when
 * it handles a commit: an event handler, and a saga's `@OnCommitted` handler; a
 * saga's `@OnRejected` handler alone is not, since the rejection it handles
 * ended the wait, and a handler of both receipts is.
 */
function isWaitHop(subscription: {
  readonly rejected?: readonly string[];
  readonly committed?: readonly string[];
}): boolean {
  return (
    subscription.rejected === undefined || subscription.committed !== undefined
  );
}
