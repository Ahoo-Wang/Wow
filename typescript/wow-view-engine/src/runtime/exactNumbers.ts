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
  QueryValueTypes,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describedField } from '../capabilities/match.js';
import type { DataViewDefinition, FieldDefinition } from '../model/index.js';
import type { RecordSource } from './source.js';

/**
 * Which `number` fields the source reads exactly (#9015), written on each
 * as `FieldDefinition.exactNumbers`: `'integer'` where the descriptor
 * declares the field's values whole numbers only, `'decimal'` where it
 * declares anything else, and where it does not describe the field what
 * the definition declares, else `'decimal'`. The source says which
 * (`readsNumberExactly`, wow-client's marks), so a condition keeps the
 * digits of a value a double cannot hold exactly where the source writes
 * them back as the number. A
 * field the source does not read so loses a flag a definition gave it; a
 * source that does not say leaves the definition as it is. The same
 * definition comes back while nothing changes, so a caller's identity
 * checks hold.
 */
export class ExactNumberFields {
  private readonly held = new WeakMap<
    DataViewDefinition,
    { signature: string; definition: DataViewDefinition }
  >();

  of(
    definition: DataViewDefinition,
    source: RecordSource | null,
    descriptor: QueryModelDescriptor | undefined,
  ): DataViewDefinition {
    const reads = source?.readsNumberExactly?.bind(source);
    if (!reads && !descriptor) return definition;
    const flags = new Map<string, FieldDefinition['exactNumbers']>();
    collect(definition.fields, undefined, reads, descriptor, flags);
    const signature = [...flags].map(entry => entry.join('=')).join(',');
    const held = this.held.get(definition);
    if (held?.signature === signature) return held.definition;
    const fields = flagged(definition.fields, '', flags);
    const next =
      fields === definition.fields ? definition : { ...definition, fields };
    this.held.set(definition, { signature, definition: next });
    return next;
  }
}

/** Each `number` field's flag by its path, an element's under its array's. */
function collect(
  fields: readonly FieldDefinition[],
  scope: string | undefined,
  reads: ((path: string) => boolean) | undefined,
  descriptor: QueryModelDescriptor | undefined,
  flags: Map<string, FieldDefinition['exactNumbers']>,
): void {
  for (const field of fields) {
    const path = scope === undefined ? field.name : `${scope}.${field.name}`;
    if (field.kind === 'number') {
      const entry = descriptor && describedField(descriptor, path, scope);
      const exactFlag =
        entry?.exactNumber === true
          ? (described(descriptor, path, scope) ?? declared(field) ?? 'decimal')
          : entry?.exactNumber === false
            ? undefined
            : reads
              ? reads(path)
                ? (described(descriptor, path, scope) ??
                  declared(field) ??
                  'decimal')
                : undefined
              : declared(field);
      flags.set(path, exactFlag);
    }
    if (field.elements) collect(field.elements, path, reads, descriptor, flags);
  }
}

/**
 * What the descriptor declares the field at `path` to hold, read as
 * narrowing reads it (`describedField`: by path or alias in its scope, a
 * map's key by the pattern it falls under, #9129): `'integer'` for whole
 * numbers alone, `'decimal'` for anything else, `undefined` when it does
 * not describe the field.
 */
function described(
  descriptor: QueryModelDescriptor | undefined,
  path: string,
  scope: string | undefined,
): FieldDefinition['exactNumbers'] {
  const types = descriptor && describedField(descriptor, path, scope)?.types;
  if (!types?.length) return undefined;
  return types.every(type => type === QueryValueTypes.INTEGER)
    ? 'integer'
    : 'decimal';
}

/** The flag a definition gave the field, where it is one. */
function declared(field: FieldDefinition): FieldDefinition['exactNumbers'] {
  return field.exactNumbers === 'integer' || field.exactNumbers === 'decimal'
    ? field.exactNumbers
    : undefined;
}

/** The fields with their flags written, the same array where none moves. */
function flagged(
  fields: FieldDefinition[],
  prefix: string,
  flags: ReadonlyMap<string, FieldDefinition['exactNumbers']>,
): FieldDefinition[] {
  let changed = false;
  const next = fields.map(field => {
    const path = `${prefix}${field.name}`;
    let written = field;
    if (field.kind === 'number' && flags.get(path) !== field.exactNumbers) {
      const flag = flags.get(path);
      written = { ...field };
      if (flag === undefined) delete written.exactNumbers;
      else written.exactNumbers = flag;
    }
    if (field.elements) {
      const elements = flagged(field.elements, `${path}.`, flags);
      if (elements !== field.elements) written = { ...written, elements };
    }
    if (written !== field) changed = true;
    return written;
  });
  return changed ? next : fields;
}
