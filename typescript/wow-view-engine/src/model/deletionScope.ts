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
  ElementFilterExpression,
  FilterExpression,
} from '@ahoo-wang/wow-client/dsl';
import { FilterOperators } from './wire.js';

/**
 * The nodes standing at the root of a condition tree or down its AND chain:
 * `root` itself, or what each of its operands stands for where `conjuncts`
 * answers them — `undefined` for a node that is no AND. An OR or a NOR is one
 * node of the chain, and nothing under it stands there.
 *
 * It is where Wow reads a snapshot query's deletion scope
 * (`QueryModelProfile.defaultScope`): a query with no `DELETION` condition
 * there answers only records that are not deleted, whatever a condition under
 * OR or NOR says (#9923). The rule's one home in this package, for what is
 * sent ({@link hasDeletionScope}) and for a tree still being written
 * (`activeDeletionLeaves`). Internal: no entry exports this module, so
 * `@ahoo-wang/wow-ai-tools` has a copy of the rule in
 * `view/normalizeFilter.ts` (`atRootAnd`), and a change here changes it too.
 */
export function conjunctsAtRoot<Node>(
  root: Node,
  conjuncts: (node: Node) => readonly Node[] | undefined,
): Node[] {
  const operands = conjuncts(root);
  return operands === undefined
    ? [root]
    : operands.flatMap(operand => conjunctsAtRoot(operand, conjuncts));
}

/** Whether `filter` chooses its own deletion scope, so Wow adds no default. */
export function hasDeletionScope(
  filter: FilterExpression | ElementFilterExpression,
): boolean {
  return conjunctsAtRoot(filter, node =>
    node.op === FilterOperators.AND ? node.operands : undefined,
  ).some(node => node.op === FilterOperators.DELETION);
}
