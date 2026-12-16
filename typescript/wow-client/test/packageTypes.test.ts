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

import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import { expect, it } from 'vitest';

it('preserves public Wow types under NodeNext without skipping declaration checks', () => {
  const file = fileURLToPath(
    new URL('./__package_consumer__.mts', import.meta.url),
  );
  const source = `
    import { CommandClient, type CommandResult, Stage, WowProblemError } from '@ahoo-wang/wow-client';
    import { aggregation, type AggregationQuery, filter, type FilterExpression } from '@ahoo-wang/wow-client/dsl';
    import {
      CommandRejectedError,
      isCommandRejectedError,
      isWowProblemError,
      type Problem,
      WowProblemError as SubpathWowProblemError,
    } from '@ahoo-wang/wow-client/errors';
    import {
      type CommandFormOpener,
      type ToolJsonObject,
      type WowCatalogProvider,
      type WowTool,
    } from '@ahoo-wang/wow-client/dsl';
    import {
      createWowCatalogProvider,
      createWowClientTools,
      type WowServiceEndpoint,
    } from '@ahoo-wang/wow-client/tools';
    const stage: Stage = Stage.COMMITTED;
    // @ts-expect-error The declarations keep the typed stages.
    const typo: Stage = 'PROCESSSED';
    const expression: FilterExpression = filter.eq('state.status', 'PAID');
    const isProblem = (error: unknown): boolean => error instanceof WowProblemError;
    const narrowError = (error: unknown): Problem | undefined =>
      isWowProblemError(error)
        ? error.problem
        : isCommandRejectedError(error)
          ? error.problem
          : undefined;
    const sameClass: typeof WowProblemError = SubpathWowProblemError;
    // @ts-expect-error CommandRejectedError takes a RefusedResult, not a number.
    const badRejection = new CommandRejectedError(42);
    const valid: AggregationQuery = { metrics: [aggregation.count('orders')] };
    // @ts-expect-error Aggregation must retain its nonempty metrics contract.
    const empty: AggregationQuery = { metrics: [] };
    // @ts-expect-error CommandResult is a real interface, not an unresolved type.
    const invalidResult: CommandResult = {};
    const send = (commands: CommandClient) => commands.wait({ command: 'shop.order.Create' });
    const buildTools = (endpoint: WowServiceEndpoint, opener: CommandFormOpener): readonly WowTool[] => {
      const catalog: WowCatalogProvider = createWowCatalogProvider({ services: { main: endpoint } });
      void catalog;
      const sample: ToolJsonObject = { ok: true };
      void sample;
      return createWowClientTools({
        services: { main: endpoint },
        commandPolicy: { enabled: true, allowedCommands: [], preferFormOpener: opener },
      });
    };
    void [valid, empty, invalidResult, stage, typo, expression, isProblem, narrowError, sameClass, badRejection, send, buildTools];
  `;
  const options: ts.CompilerOptions = {
    noEmit: true,
    strict: true,
    skipLibCheck: false,
    target: ts.ScriptTarget.ES2022,
    module: ts.ModuleKind.NodeNext,
    moduleResolution: ts.ModuleResolutionKind.NodeNext,
    types: [],
  };
  const host = ts.createCompilerHost(options);
  const read = host.readFile.bind(host);
  const exists = host.fileExists.bind(host);
  host.readFile = name => (name === file ? source : read(name));
  host.fileExists = name => name === file || exists(name);
  const program = ts.createProgram([file], options, host);
  expect(
    ts
      .getPreEmitDiagnostics(program)
      .map(diagnostic =>
        ts.flattenDiagnosticMessageText(diagnostic.messageText, '\n'),
      ),
  ).toEqual([]);
}, 20_000);
