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

import { useCallback, type Dispatch, type SetStateAction } from 'react';
import type { ActionInput } from '../runtime/actions.js';

/** A pressed action's input, with the fields the reader changed in it. */
interface Entered {
  readonly input: ActionInput;
  readonly edited?: readonly string[];
}

/**
 * The input after a write of `name`: the reader's own (`byReader`) counts
 * the field as edited; a fill for the reader never lands on a field the
 * reader edited, and is not counted.
 */
export function enterInput<P extends Entered>(
  last: P | null,
  name: string,
  value: unknown,
  byReader: boolean,
): P | null {
  if (!last) return last;
  const edited = last.edited ?? [];
  if (!byReader && edited.includes(name)) return last;
  return {
    ...last,
    input: { ...last.input, [name]: value },
    ...(byReader && !edited.includes(name)
      ? { edited: [...edited, name] }
      : {}),
  };
}

/** The dialog's `setInput` (the reader's) and `fillInput` (for the reader). */
export function useInputWriters<P extends Entered>(
  setPressed: Dispatch<SetStateAction<P | null>>,
): {
  readonly setInput: (name: string, value: unknown) => void;
  readonly fillInput: (name: string, value: unknown) => void;
} {
  const setInput = useCallback(
    (name: string, value: unknown) =>
      setPressed(last => enterInput(last, name, value, true)),
    [setPressed],
  );
  const fillInput = useCallback(
    (name: string, value: unknown) =>
      setPressed(last => enterInput(last, name, value, false)),
    [setPressed],
  );
  return { setInput, fillInput };
}
