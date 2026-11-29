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

import { join } from 'node:path';
import { relativeModuleSpecifier } from '../../emit/imports';
import type { ModuleSet } from '../../emit/moduleBuilder';
import type { AggregateModel, ContextModel } from '../../manifest/model';
import {
  aggregateCodeOf,
  contractMemberName,
  errorConstantName,
  sharedCodeName,
} from '../../manifest/names';
import { quoteStringLiteral } from '../../naming/naming';
import { addStatement, doc, union, WOW_CLIENT } from './generatedModule';

/** An error of a context's Manifest, by the constant it is named by. */
type ErrorEntry = ContextModel['errors'][number];

/**
 * The errors of `aggregate`, its codes (`context.aggregate.name`), or,
 * without one, those the context shares: each by its constant, the name of
 * what follows its aggregate or its context ({@link errorConstantName}). No
 * two share a constant: `checkGeneratedNames` refuses a Manifest where two
 * would (`wrong-amount` and `wrong_amount`), as the Kotlin contract does.
 */
export function errorsOf(
  context: ContextModel,
  aggregate?: AggregateModel,
): { readonly member: string; readonly error: ErrorEntry }[] {
  const codes = new Set<string>();
  return context.errors.flatMap(error => {
    // One code listed twice is one constant.
    if (codes.has(error.code)) return [];
    codes.add(error.code);
    if (aggregate !== undefined) {
      const local = aggregateCodeOf(context.name, aggregate.name, error.code);
      return local === undefined
        ? []
        : [{ member: errorConstantName(local), error }];
    }
    const ofAnAggregate = context.aggregates.some(
      each =>
        aggregateCodeOf(context.name, each.name, error.code) !== undefined,
    );
    if (ofAnAggregate) return [];
    const local = sharedCodeName(context.name, error.code);
    return [{ member: errorConstantName(local), error }];
  });
}

/** The `Errors` member of a contract constant, or nothing when it has none. */
export function errorsMember(
  errors: ReturnType<typeof errorsOf>,
  indent: string,
): string {
  if (errors.length === 0) return '';
  const members = errors.map(
    ({ member, error }) =>
      `${doc([`${error.status}: ${error.description ?? error.code}`], `${indent}  `)}${indent}  ${member}: ${quoteStringLiteral(error.code)},`,
  );
  return `${indent}Errors: {\n${members.join('\n')}\n${indent}},\n`;
}

export function emitContract(
  context: ContextModel,
  modules: ModuleSet,
  outputDir: string,
): void {
  const module = modules.module(`${context.directory}/contract.ts`);
  const contract = `${context.typeName}Contract`;
  module.imports.add(WOW_CLIENT, ['Hop']);
  for (const aggregate of context.aggregates) {
    module.imports.add(
      relativeModuleSpecifier(
        module.directoryPath,
        join(outputDir, aggregate.directory, 'aggregate.ts'),
      ),
      [`${aggregate.typeName}Aggregate`],
    );
  }
  const aggregates = context.aggregates.map(
    aggregate =>
      `  ${contractMemberName(aggregate.typeName)}: ${aggregate.typeName}Aggregate,\n`,
  );
  const hasSubscriptions = context.subscriptions.length > 0;
  const name = `${contract}.NAME`;
  const hops = [
    `${doc([`Until a command of \`${context.name}\` passed admission.`], '    ')}    accepted: (): Hop => Hop.accepted(${name}),`,
    `${doc([`Until a command's events are appended to the log of \`${context.name}\`.`], '    ')}    committed: (): Hop => Hop.committed(${name}),`,
    `${doc([`Until the snapshot of \`${context.name}\` holds the commit.`], '    ')}    snapshot: (): Hop => Hop.snapshot(${name}),`,
    `${doc([`Until the store the snapshot queries of \`${context.name}\` read holds the commit.`], '    ')}    queryable: (): Hop => Hop.queryable(${name}),`,
  ];
  if (hasSubscriptions) {
    hops.push(
      `${doc([`Until a subscription of \`${context.name}\` handled the commit.`], '    ')}    handled: (subscription: ${context.typeName}Subscription): Hop => Hop.handled(subscription, ${name}),`,
    );
  }
  const wait = `${doc([`The hops of a wait chain (\`Wow-Wait\`) in \`${context.name}\`, as the Kotlin contract's \`Wait\` holds them. \`WaitPlan.of(...)\` chains them, those of other contexts too.`], '  ')}  Wait: {\n${hops.join('\n')}\n  },\n`;
  addStatement(
    module,
    `${doc([
      `The bounded context \`${context.name}\`: its name, its error codes, its wait hops and its aggregates, as the Kotlin \`${contract}\` names them. A problem's \`code\` is one of its \`Errors\`, or of an aggregate's.`,
      context.description,
    ])}export const ${contract} = {\n  NAME: ${quoteStringLiteral(context.name)},\n${errorsMember(errorsOf(context), '  ')}${wait}${aggregates.join('')}} as const;`,
  );
  addStatement(
    module,
    `${doc([`An error code of \`${context.name}\`, of the context or of one of its aggregates.`])}export type ${context.typeName}ErrorCode = ${union(context.errors.map(error => quoteStringLiteral(error.code)))};`,
  );
  if (hasSubscriptions) {
    addStatement(
      module,
      `${doc([`The subscriptions of \`${context.name}\` a \`handled\` hop names.`])}export type ${context.typeName}Subscription = ${union(context.subscriptions.map(quoteStringLiteral))};`,
    );
  }
}
