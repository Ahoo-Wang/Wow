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

import type { ToolJsonValue } from '../core/contract.js';
import type { FormFieldDescriptor, FormFieldOption } from './types.js';

/**
 * Which option of a form a value names. A model often has only the text of
 * one (`"1"` for `1`, a label, a boolean as a search answers it), and a form
 * keeps what it is given: so a value is read as the one option it names, and
 * what goes into the form is always that option's own value.
 */

/** The most options an error lists. */
const MAX_LISTED_OPTIONS = 15;

/** An option, with what every entry of the same value says of it. */
interface Choice {
  readonly value: FormFieldOption['value'];
  readonly labels: string[];
  selectable: boolean;
}

/** The value a field takes, or why it takes none. */
export type OptionReading =
  | {
      readonly ok: true;
      readonly value: ToolJsonValue;
      /** The options that were named by something else than their value. */
      readonly read: readonly string[];
    }
  | { readonly ok: false; readonly message: string };

type ChoiceReading =
  | { readonly ok: true; readonly choice: Choice; readonly exact: boolean }
  | { readonly ok: false; readonly why: string };

/** Those of `options` whose value is written as `raw` is (`2` for `'2'`). */
export function optionsSpelled<T extends { readonly value: unknown }>(
  options: readonly T[],
  raw: string | number | boolean,
): T[] {
  return options.filter(option => String(option.value) === String(raw));
}

function choicesOf(options: readonly FormFieldOption[]): Choice[] {
  const choices = new Map<FormFieldOption['value'], Choice>();
  for (const { value, label, disabled } of options) {
    const choice = choices.get(value);
    if (choice === undefined) {
      choices.set(value, { value, labels: [label], selectable: !disabled });
      continue;
    }
    if (!choice.labels.includes(label)) choice.labels.push(label);
    choice.selectable ||= !disabled;
  }
  return [...choices.values()];
}

/** `choice` as a message names it: `1 (High)`. */
function shown({ value, labels }: Choice): string {
  const spelled = JSON.stringify(value);
  const said = labels.filter(label => label !== '' && label !== String(value));
  return said.length > 0 ? `${spelled} (${said.join(' / ')})` : spelled;
}

function listed(choices: readonly Choice[]): string {
  const first = choices.slice(0, MAX_LISTED_OPTIONS).map(shown).join(', ');
  return choices.length > MAX_LISTED_OPTIONS ? `${first}, ...` : first;
}

/** The choices `raw` names by its spelling or by a label, of the first way that finds any. */
function choicesNamed(choices: readonly Choice[], raw: unknown): Choice[] {
  if (typeof raw === 'number') {
    // One that may be another than was written, or none, names nothing.
    return Number.isFinite(raw) &&
      (Number.isSafeInteger(raw) || !Number.isInteger(raw))
      ? optionsSpelled(choices, raw)
      : [];
  }
  if (typeof raw === 'boolean') return optionsSpelled(choices, raw);
  if (typeof raw !== 'string') return [];
  const text = raw.trim();
  if (text === '') return [];
  const spelled = new Set([
    ...optionsSpelled(choices, text),
    ...choices.filter(({ labels }) =>
      labels.some(label => label.trim() === text),
    ),
  ]);
  if (spelled.size > 0) return [...spelled];
  const lower = text.toLowerCase();
  return choices.filter(({ labels }) =>
    labels.some(label => label.trim().toLowerCase() === lower),
  );
}

/**
 * The choice `raw` names: the one of that very value, else the one it spells
 * or whose label it is, else the one whose label it is in another case. More
 * than one is none, and so is one that is disabled.
 */
function choiceNamed(choices: readonly Choice[], raw: unknown): ChoiceReading {
  const same = choices.find(choice => Object.is(choice.value, raw));
  const named = same === undefined ? choicesNamed(choices, raw) : [same];
  if (named.length > 1) {
    return {
      ok: false,
      why: `is ambiguous: it names ${listed(named)}. Pass the exact value of one of them.`,
    };
  }
  const [choice] = named;
  if (choice === undefined) {
    return {
      ok: false,
      why:
        typeof raw === 'number' &&
        Number.isInteger(raw) &&
        !Number.isSafeInteger(raw)
          ? 'is a number too wide for JSON to hold exactly, so it may be another than was meant: pass the value of the option as a string.'
          : "is not among the field's selectable options.",
    };
  }
  return choice.selectable
    ? { ok: true, choice, exact: same !== undefined }
    : { ok: false, why: `names ${shown(choice)}, which is disabled.` };
}

/** What `field` takes for `raw`: the value of the option it names, or of each of several. */
export function readOptionValue(
  field: FormFieldDescriptor,
  raw: ToolJsonValue,
): OptionReading {
  const choices = choicesOf(field.options ?? []);
  const selectable = choices.filter(choice => choice.selectable);
  const refused = (message: string): OptionReading => ({
    ok: false,
    message:
      selectable.length > 0
        ? `${message} Allowed values: ${listed(selectable)}${field.required ? '' : ' (or null to clear)'}.`
        : message,
  });
  if (raw === null) {
    return field.required
      ? refused(`Required field "${field.path}" cannot be cleared with null.`)
      : { ok: true, value: null, read: [] };
  }
  if (choices.length === 0) return { ok: true, value: raw, read: [] };
  const several = field.type === 'multi_enum';
  if (several && !Array.isArray(raw)) {
    return refused(`Value for "${field.path}" must be an array of options.`);
  }
  const taken = new Map<FormFieldOption['value'], string | undefined>();
  for (const [index, entry] of (several
    ? (raw as readonly ToolJsonValue[])
    : [raw]
  ).entries()) {
    const reading = choiceNamed(choices, entry);
    if (!reading.ok) {
      const which = several ? `Entry ${index} of the value` : 'Value';
      return refused(`${which} for "${field.path}" ${reading.why}`);
    }
    const { choice, exact } = reading;
    taken.set(
      choice.value,
      taken.get(choice.value) ?? (exact ? undefined : shown(choice)),
    );
  }
  const values = [...taken.keys()];
  return {
    ok: true,
    value: several ? values : values[0],
    read: [...taken.values()].filter(said => said !== undefined),
  };
}
