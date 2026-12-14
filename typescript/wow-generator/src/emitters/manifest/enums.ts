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
import type { ContextModel } from '../../manifest/model';
import { quoteStringLiteral } from '../../naming/naming';
import { addStatement, doc } from './generatedModule';

/**
 * Emits `<context>/enums.ts` with the typed `as const` wording-key map
 * (`<Context>EnumWordingKeys`) and union type (`<Context>EnumWordingKey`) for
 * every string enumeration reachable from `context`. Emits nothing when the
 * context has no string enumerations.
 */
export function emitEnumWordings(
  context: ContextModel,
  modules: ModuleSet,
): void {
  if (context.enums.length === 0) return;
  const module = modules.module(`${context.directory}/enums.ts`);
  const keysName = `${context.typeName}EnumWordingKeys`;
  const keyTypeName = `${context.typeName}EnumWordingKey`;
  const members = context.enums.map(entry => {
    const valuesDoc = entry.values.map(quoteStringLiteral).join(' | ');
    return `${doc([`Values: \`${valuesDoc}\``], '  ')}  ${entry.constant}: ${quoteStringLiteral(entry.key)},`;
  });
  addStatement(
    module,
    `${doc([
      `Typed wording lookup keys for the string enumerations of \`${context.name}\`: named enum types (\`<TypeName>\`) and inline enum properties (\`<TypeName>.<property>\`, nested through inline objects and arrays). Reference these constants or {@link ${keyTypeName}} so schema renames or nested-object extractions fail at TypeScript compile time.`,
    ])}export const ${keysName} = {\n${members.join('\n')}\n} as const;`,
  );
  addStatement(
    module,
    `${doc([`A string-enumeration wording lookup key of \`${context.name}\`.`])}export type ${keyTypeName} = (typeof ${keysName})[keyof typeof ${keysName}];`,
  );
}
