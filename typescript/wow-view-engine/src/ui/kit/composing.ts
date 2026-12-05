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

import type { KeyboardEvent as ReactKeyboardEvent } from 'react';

/**
 * Whether this key belongs to an input method's composition: the Enter that
 * accepts the composed reading, the Escape that drops the candidate list,
 * the arrow that walks it. Such a key is the input method's, never a command
 * of the field it was typed in — a handler that commits, cancels or moves
 * the focus on a key asks this first and leaves the key alone.
 *
 * Two signals, because browsers disagree on the last key of a composition.
 * Chrome and Firefox deliver it with `isComposing` set. WebKit (Safari)
 * ends the composition first and delivers the confirming keydown after
 * `compositionend`, with `isComposing` already false; its `keyCode` is still
 * 229, the code every browser gives a key the input method is processing.
 * Reading `isComposing` alone lets Safari's confirming Enter through.
 *
 * Takes React's event or the DOM's; React's own event has no `isComposing`,
 * so its native event is read.
 */
export function isComposingKey(
  event: KeyboardEvent | ReactKeyboardEvent<Element>,
): boolean {
  const native = 'nativeEvent' in event ? event.nativeEvent : event;
  return native.isComposing || native.keyCode === 229;
}
