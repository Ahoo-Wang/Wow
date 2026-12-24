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

import type { FieldOption } from '../../model/index.js';
import type { DisplayContext, DisplayField } from './display.js';

/**
 * The options that apply to `field` under `context`: static `field.options`
 * when declared, else remote options resolved via `context.optionsFor`.
 */
export function effectiveOptions(
  field: Pick<DisplayField, 'options' | 'remote'>,
  context?: Pick<DisplayContext, 'optionsFor'>,
): readonly FieldOption[] | undefined {
  if (field.options && field.options.length > 0) return field.options;
  if (field.remote !== undefined) return context?.optionsFor?.(field.remote);
  return undefined;
}

/** The option that names `value`. */
export function optionOf(
  value: unknown,
  options: readonly FieldOption[],
): FieldOption | undefined {
  // A yes-or-no field names its two answers as the options `'true'` and
  // `'false'` (「新客」「老客」): an option's value is a string or a number.
  const key = typeof value === 'boolean' ? String(value) : value;
  return options.find(option => option.value === key);
}

/** The label of each value an enum holds; `undefined` when none is known. */
export function optionLabel(
  value: unknown,
  options: readonly FieldOption[],
  say: (value: string) => string = SAID,
  join = ', ',
): string | undefined {
  return optionLabels(value, options, say)?.join(join);
}

/** A label as it is written: where no surface says how it is shown. */
export const SAID = (value: string) => value;

/**
 * One label per value, in order, or `undefined` when the options name none of
 * them — a code the definition no longer lists is shown as it came, but a
 * value nothing at all is known about is left to the caller's own rendering.
 */
export function optionLabels(
  value: unknown,
  options: readonly FieldOption[],
  say: (value: string) => string,
): string[] | undefined {
  const labelOf = (item: unknown) => {
    const label = optionOf(item, options)?.label;
    return label === undefined ? undefined : say(label);
  };
  const items = Array.isArray(value) ? value : [value];
  return items.some(item => labelOf(item) !== undefined)
    ? items.map(item => labelOf(item) ?? String(item))
    : undefined;
}
