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

import { GeneratorError } from '../api/errors';
import type { ManifestCommand, ManifestDocument } from './document';

/**
 * The naming rules of a Manifest, as the Kotlin `NameRules`
 * (`api/api/src/main/kotlin/me/ahoo/wow/api/naming/NameRules.kt`) defines
 * them for the compiler, the kernel and the Kotlin contract generator, and
 * the Kotlin `ContextName`
 * (`api/manifest/src/main/kotlin/me/ahoo/wow/manifest/ContextName.kt`) for a
 * context's name: the cases of `test/fixtures/name-rules.json`, which a test
 * of each side reads, hold the two equal.
 *
 * The rules are ASCII, and narrower than "an identifier can be taken from
 * it": a name is also a segment of a topic, of a URL path and of a `Wow-Wait`
 * hop, and here of a directory of the generated client.
 */

/**
 * What a context's name matches: lower-case letters, digits and `-`, starting
 * with a letter, each `-` between two letters or digits. Never a dot, which separates the context
 * from the aggregate and the type (`context.aggregate.Command`), nor `--`,
 * which a store's table name reads as the `__` joining context and aggregate.
 */
export const CONTEXT_NAME_PATTERN = '[a-z][a-z0-9]*(?:-[a-z0-9]+)*';

/**
 * What a name matches: an aggregate's, a command's, an event's, a processor's
 * or a handler's. A letter, then letters, digits, `_` and `-`; never a dot,
 * which joins the names (`context.aggregate.Command`, `processor.handler`).
 */
export const NAME_PATTERN = '[A-Za-z][A-Za-z0-9_-]*';

/**
 * What an aggregate's name matches: a name without two separators (`_`, `-`)
 * in a row, which a store's table name would read as the `__` joining context
 * and aggregate (`wow_snapshot__<context>__<aggregate>`).
 */
export const AGGREGATE_NAME_PATTERN = '[A-Za-z](?:[_-]?[A-Za-z0-9])*[_-]?';

/** What a segment of an error code matches; a code is its segments joined by dots. */
export const CODE_SEGMENT_PATTERN = '[A-Za-z0-9][A-Za-z0-9_-]*';

/** What a name of the framework's own matches: `wow`, then names after dots. */
export const FRAMEWORK_NAME_PATTERN = `wow(?:\\.${NAME_PATTERN})+`;

const RESERVED_AGGREGATE_REASONS: Readonly<Record<string, string>> = {
  schedule: "used by the context's built-in job aggregate",
  snapshot: "used by the context's built-in snapshot rebuild aggregate",
};

/** The aggregate names reserved for each context's built-in aggregates (ignoring ASCII case). */
export const RESERVED_AGGREGATE_NAMES: readonly string[] = Object.keys(
  RESERVED_AGGREGATE_REASONS,
);

const CONTEXT_NAME = new RegExp(`^${CONTEXT_NAME_PATTERN}$`);
const NAME = new RegExp(`^${NAME_PATTERN}$`);
const AGGREGATE_NAME = new RegExp(`^${AGGREGATE_NAME_PATTERN}$`);
const CODE_SEGMENT = new RegExp(`^${CODE_SEGMENT_PATTERN}$`);
const FRAMEWORK_NAME = new RegExp(`^${FRAMEWORK_NAME_PATTERN}$`);

/** Whether `name` is a context's name. */
export function isContextName(name: string): boolean {
  return CONTEXT_NAME.test(name);
}

/** Whether `name` is a name. */
export function isName(name: string): boolean {
  return NAME.test(name);
}

/** Whether `name` is an aggregate's name: a name without two separators in a row. */
export function isAggregateName(name: string): boolean {
  return AGGREGATE_NAME.test(name);
}

/** Whether `code` is an error code. */
export function isCode(code: string): boolean {
  return code.split('.').every(segment => CODE_SEGMENT.test(segment));
}

/** Whether `name` is a name of the framework's own (`wow.lifecycle.DeleteAggregate`). */
export function isFrameworkName(name: string): boolean {
  return FRAMEWORK_NAME.test(name);
}

/** Whether `name` is an aggregate name the framework reserves (ignoring ASCII case). */
export function isReservedAggregateName(name: string): boolean {
  return Object.hasOwn(RESERVED_AGGREGATE_REASONS, name.toLowerCase());
}

const CONTEXT_NAME_RULE = `a context's name is lower-case letters, digits and '-', starting with a letter, each '-' between two letters or digits (${CONTEXT_NAME_PATTERN}), such as eshop-catalog; a dot separates the context from the aggregate in type names such as context.aggregate.Command, and "__" in the names of its storage, where '-' is read as '_'`;

const NAME_RULE = `a name starts with a letter and holds only letters, digits, '_' and '-' (${NAME_PATTERN}), such as order-item; a dot separates a context, an aggregate and a type, and the generated contracts take an identifier from every name`;

const CODE_RULE = `a code is segments joined by dots, each starting with a letter or a digit and holding only letters, digits, '_' and '-' (${CODE_SEGMENT_PATTERN}), such as shop.cart.out-of-stock`;

/** What is wrong with `code`, which is no code: the segment at fault. */
function codeFault(code: string): string {
  const segments = code.split('.');
  const at = segments.findIndex(segment => !CODE_SEGMENT.test(segment));
  if (segments[at] !== '') return `its segment "${segments[at]}" is not one`;
  if (segments.length === 1) return 'it is empty';
  if (at === segments.length - 1)
    return 'its last segment is empty (it ends in a dot)';
  if (at === 0) return 'its first segment is empty (it starts with a dot)';
  return `its segment ${at + 1} is empty (two dots in a row)`;
}

/** What every refusal ends with: the compiler never writes such a Manifest. */
const NOT_COMPILED =
  'The Wow compiler refuses it, so this Manifest did not come from one: correct what wrote it.';

function refuseName(entry: string): never {
  throw new GeneratorError(
    'specification',
    `${entry} is not a name: ${NAME_RULE}. ${NOT_COMPILED}`,
  );
}

/**
 * Refuses a name listed a second time among `names`, naming it by `what` of
 * it: a name is an entry's identity, so one of two entries of a name would be
 * generated over the other.
 */
function refuseRepeated(
  names: readonly string[],
  what: (name: string) => string,
): void {
  const seen = new Set<string>();
  for (const name of names) {
    if (seen.has(name)) {
      throw new GeneratorError(
        'specification',
        `${what(name)} is listed twice: a context is listed once in a Manifest, and an aggregate once in its context, as the Wow build writes them. Correct what wrote this Manifest.`,
      );
    }
    seen.add(name);
  }
}

/**
 * Refuses a Manifest whose contexts the Kotlin reader (`ManifestTree.read`)
 * refuses too, before anything of it is read: a context's name the Wow
 * compiler would refuse, a context's name listed twice, or an aggregate's
 * listed twice in one context. Run on the document as written, before what
 * holds a value this generator does not know is left out, so an aggregate
 * left out hides no repeated name, as in the Kotlin reader.
 *
 * @param manifest - The Manifest, as written
 * @throws GeneratorError of kind `specification` naming the entry
 */
export function checkContexts(manifest: ManifestDocument): void {
  for (const context of manifest.contexts) {
    if (!isContextName(context.name)) {
      throw new GeneratorError(
        'specification',
        `The context ${JSON.stringify(context.name)} is not a context's name: ${CONTEXT_NAME_RULE}. ${NOT_COMPILED}`,
      );
    }
  }
  refuseRepeated(
    manifest.contexts.map(context => context.name),
    name => `The context ${name}`,
  );
  for (const context of manifest.contexts) {
    refuseRepeated(
      (context.aggregates ?? []).map(aggregate => aggregate.name),
      name => `The aggregate ${name} of the context ${context.name}`,
    );
  }
}

/**
 * Refuses a Manifest that holds a name the Wow compiler would refuse, naming
 * the entry: an aggregate's, a command's or an event's (one of the
 * framework's own apart), each part of a subscription's (`processor.handler`),
 * or an error code. Nothing is generated from such a name: no identifier
 * guessed for it, and no directory named after it. A context's name is
 * {@link checkContexts}'. A command named in the framework's namespace
 * (`wow.…`) that is not a system command is refused too, as the Manifest
 * merger refuses it (`ManifestMerger`, "takes a name the framework
 * reserves"): so a domain command's name has no dot (#7513).
 *
 * @param manifest - The Manifest
 * @throws GeneratorError of kind `specification` naming the entry and the rule
 */
export function checkNames(manifest: ManifestDocument): void {
  for (const context of manifest.contexts) {
    const of = `of the context ${context.name}`;
    const typeName = (kind: string, name: string, owner: string) => {
      if (!isName(name) && !isFrameworkName(name)) {
        refuseName(`The ${kind} ${JSON.stringify(name)} ${owner}`);
      }
    };
    const commandName = (
      command: Pick<ManifestCommand, 'name' | 'system'>,
      owner: string,
    ) => {
      typeName('command', command.name, owner);
      if (isFrameworkName(command.name) && command.system !== true) {
        throw new GeneratorError(
          'specification',
          `The command ${JSON.stringify(command.name)} ${owner} takes a name the framework reserves (wow.*), which only a system command may. ${NOT_COMPILED}`,
        );
      }
    };
    for (const aggregate of context.aggregates ?? []) {
      if (!isName(aggregate.name)) {
        refuseName(`The aggregate ${JSON.stringify(aggregate.name)} ${of}`);
      }
      if (!isAggregateName(aggregate.name)) {
        throw new GeneratorError(
          'specification',
          `The aggregate ${JSON.stringify(aggregate.name)} ${of} has two separators in a row, which fold to the "__" that joins the context and the aggregate in the names of its storage: an aggregate's name holds no two of '_' and '-' in a row (${AGGREGATE_NAME_PATTERN}). ${NOT_COMPILED}`,
        );
      }
      const canonical = aggregate.name.toLowerCase();
      if (Object.hasOwn(RESERVED_AGGREGATE_REASONS, canonical)) {
        throw new GeneratorError(
          'specification',
          `The aggregate ${JSON.stringify(aggregate.name)} ${of} takes the reserved name ${JSON.stringify(canonical)} (${RESERVED_AGGREGATE_REASONS[canonical]}). ${NOT_COMPILED}`,
        );
      }
      const owner = `of the aggregate ${aggregate.name} ${of}`;
      for (const command of aggregate.commands ?? []) {
        commandName(command, owner);
      }
      for (const event of aggregate.events ?? []) {
        typeName('event', event.name, owner);
      }
    }
    for (const command of context.commands ?? []) {
      commandName(command, of);
    }
    for (const subscription of context.subscriptions ?? []) {
      if (!subscription.name.split('.').every(isName)) {
        refuseName(
          `The subscription ${JSON.stringify(subscription.name)} ${of}, a processor's name and a handler's joined by a dot,`,
        );
      }
      for (const handler of subscription.handlers ?? []) {
        if (!handler.name.split('.').every(isName)) {
          refuseName(
            `The handler ${JSON.stringify(handler.name)} of subscription ${JSON.stringify(subscription.name)} ${of}, a processor's name and a handler's joined by a dot,`,
          );
        }
      }
    }
    for (const error of context.errors ?? []) {
      if (!isCode(error.code)) {
        throw new GeneratorError(
          'specification',
          `The error code ${JSON.stringify(error.code)} ${of} is not a code: ${codeFault(error.code)}; ${CODE_RULE}. ${NOT_COMPILED}`,
        );
      }
    }
  }
}
