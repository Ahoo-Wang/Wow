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

/**
 * A registered definition as the views over it run on it, for a companion
 * package that judges a view nobody has opened: `ViewEngine.definitions`
 * holds it as declared, which lacks what only its source says of a field.
 */

import type { DataViewDefinition, ViewDefinition } from '../model/index.js';
import type { SourceCapabilities } from './capabilities.js';

/** What each engine reads its definitions by, by the map it holds them in. */
const READERS = new WeakMap<
  ReadonlyMap<string, ViewDefinition>,
  SourceCapabilities
>();

/** Tells what the engine holding `definitions` reads them by. */
export function readsInForce(
  definitions: ReadonlyMap<string, ViewDefinition>,
  capabilities: SourceCapabilities,
): void {
  READERS.set(definitions, capabilities);
}

/**
 * The definition registered under `id`, narrowed to what its source is held
 * to admit and mark; as declared while its source has not described itself.
 *
 * @experimental
 */
export function definitionInForce(
  engine: { readonly definitions: ReadonlyMap<string, ViewDefinition> },
  id: string,
): ViewDefinition | undefined {
  const declared = engine.definitions.get(id);
  const capabilities = READERS.get(engine.definitions);
  return capabilities && declared?.kind === 'data'
    ? capabilities.inForce(declared)
    : declared;
}

/**
 * {@link definitionInForce} once its source has described itself, which is
 * asked for as an opening view asks: waited for no longer than one waits.
 *
 * @experimental
 */
export async function definitionOnceDescribed(
  engine: { readonly definitions: ReadonlyMap<string, ViewDefinition> },
  id: string,
): Promise<ViewDefinition | undefined> {
  const declared = engine.definitions.get(id);
  if (declared) await READERS.get(engine.definitions)?.prepare(declared);
  return definitionInForce(engine, id);
}

/** What each board and its panels have been read by since it was opened. */
const READ_BY = new WeakMap<object, Set<DataViewDefinition>>();

/** Notes that `board`, or a panel of it, names its fields as `definition` does. */
export function readBy(board: object, definition: DataViewDefinition): void {
  const read = READ_BY.get(board);
  if (read) read.add(definition);
  else READ_BY.set(board, new Set([definition]));
}

/**
 * The definitions a board and its panels have been read by since it was opened:
 * they name fields as these do, also where a source has described itself anew
 * since then and {@link definitionInForce} answers another.
 *
 * @experimental
 */
export function definitionsReadBy(
  board: object,
): readonly DataViewDefinition[] {
  return [...(READ_BY.get(board) ?? [])];
}
