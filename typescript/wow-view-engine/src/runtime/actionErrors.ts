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
 * The errors of a declared action's run (`actions.ts`): a record refused
 * when it came to its turn, and a form the source refused.
 */

import { isNamedError } from '../model/index.js';

/**
 * A record the engine did not send the command to, because the action
 * refused it when it came to its turn. It carries the reason as the host
 * gave it (a key stays a key), where a thrown error is read for the
 * source's words.
 * @experimental
 */
export class ActionRefusedError extends Error {
  readonly reason: string;
  constructor(reason: string) {
    super(reason);
    this.name = 'ActionRefusedError';
    this.reason = reason;
  }
}

/**
 * By name and shape, as every guard of the engine's errors
 * (`isViewStoreError`, `isActionInputError`): recognizes an explicit
 * host-written {@link ActionRefusedError} across bundle copies.
 */
export function isActionRefusedError(
  error: unknown,
): error is ActionRefusedError {
  if (!isNamedError(error, 'ActionRefusedError')) return false;
  return typeof (error as { reason?: unknown }).reason === 'string';
}

/**
 * What an action's `run` throws when the source refused what the form gave
 * — a value it cannot read, a number past its range — rather than the
 * record. The form comes back over the records it was refused for, with
 * what was typed: each field `fields` names marked with its reason, which
 * holds while the field keeps the value refused, and `reason` said above
 * the fields where it names none of them. Any other failure closes the
 * form and is said on the outcome line.
 *
 * `ActionFormField.optionsFor` may also throw an `ActionInputError` to
 * surface an explicit host-written error message in the action dialog
 * (#9930).
 */
export class ActionInputError extends Error {
  /** The source's reason, in its own words. */
  readonly reason: string;
  /** Why each field it names was refused, by the form's field name. */
  readonly fields: Readonly<Record<string, string>>;
  constructor(reason: string, fields: Readonly<Record<string, string>> = {}) {
    super(reason);
    this.name = 'ActionInputError';
    this.reason = reason;
    this.fields = { ...fields };
  }
}

/**
 * By name and shape, as every guard of the engine's errors
 * (`isViewStoreError`): an `ActionInputError` a host's action throws from
 * another copy of this package, or one it builds itself, is the same
 * refusal of the form.
 * @experimental
 */
export function isActionInputError(error: unknown): error is ActionInputError {
  if (!isNamedError(error, 'ActionInputError')) return false;
  const { reason, fields } = error as { reason?: unknown; fields?: unknown };
  return (
    typeof reason === 'string' &&
    typeof fields === 'object' &&
    fields !== null &&
    Object.values(fields).every(value => typeof value === 'string')
  );
}
