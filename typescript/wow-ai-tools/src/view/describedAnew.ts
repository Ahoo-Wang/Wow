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
 * Whether a board is still read by the definitions in force. It names the
 * fields of its panels' views as they were when it read them, so where its data
 * gives one another name or mark while the board is open, nothing of it is read
 * or changed until it is opened again.
 */

import type {
  DataViewDefinition,
  ViewEngine,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import {
  definitionInForce,
  definitionsReadBy,
} from '@ahoo-wang/wow-view-engine/spi';
import type { ToolJsonObject } from '../core/contract.js';
import { stableFingerprint } from '../core/snapshots.js';
import { collectDefinitionFields } from './definitionFields.js';
import { isWithheldIn } from './lookupModes.js';
import { toolError } from './text.js';

/** An open view as it is asked about here; one that is no board is read anew at once. */
type Board = Pick<ViewRuntime, 'definition' | 'getSnapshot'>;

/** Each name `definition` holds of a field, by how it is marked: `''` where not. */
function marksOf(definition: DataViewDefinition): ReadonlyMap<string, string> {
  const { access, fields, narrowing } = definition;
  const withheld = [
    ...(narrowing?.withheld ?? []),
    ...(access?.maskedColumns ?? []),
    ...(access?.joinMasks ?? []).flatMap(mask => mask.columns),
  ];
  const marks = new Map(withheld.map(name => [name, 'withheld']));
  for (const [path, field] of collectDefinitionFields(fields)) {
    const isWithheld = isWithheldIn(definition, field);
    marks.set(
      path,
      isWithheld || field.sensitivity
        ? stableFingerprint([isWithheld, field.sensitivity])
        : '',
    );
  }
  return marks;
}

/** Whether `is` gives a field `was` names another name, or any another mark. */
function differs(was: DataViewDefinition, is: DataViewDefinition): boolean {
  const before = marksOf(was);
  const now = marksOf(is);
  return (
    stableFingerprint(was.narrowing?.renamed) !==
      stableFingerprint(is.narrowing?.renamed) ||
    [...before].some(([name, mark]) => now.get(name) !== mark) ||
    [...now].some(([name, mark]) => mark !== '' && !before.has(name))
  );
}

/**
 * Whether the data of a board has described itself anew since the board was
 * opened: by other names or marks alone, whatever else changed.
 */
export function isDescribedAnew(runtime: Board, engine: ViewEngine): boolean {
  return definitionsReadBy(runtime).some(read => {
    const now = definitionInForce(engine, read.id);
    return now?.kind === 'data' && now !== read && differs(read, now);
  });
}

/** Refuses to read or change a board whose data {@link isDescribedAnew}. */
export function describedAnewRefusal(
  runtime: Board,
  engine: ViewEngine,
): ToolJsonObject | undefined {
  if (!isDescribedAnew(runtime, engine)) return undefined;
  return toolError(
    'conflict',
    'The data of this dashboard has described itself anew since it was opened: it has to be opened again before anything of it is read or changed.',
    {
      definitionId: runtime.definition.id,
      instanceId: runtime.getSnapshot().saved?.id ?? null,
      hint: 'Ask the user to save what is not saved, then to load the page again, or to open another view and then this dashboard; asked for while it is open, it is not opened again.',
    },
  );
}
