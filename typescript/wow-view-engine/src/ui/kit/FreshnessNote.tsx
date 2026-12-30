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

import { freshnessIssue } from '../../runtime/freshness.js';
import type { ReadFreshness } from '../../runtime/source.js';
import { AlertTitle } from '../components/alert.js';
import { LineAlert } from './alerts.js';
import { useViewMessages } from './MessagesProvider.js';

/**
 * Says that what was read beside the view — a file of rows, one record read
 * whole — may not be what the data holds now, in the words the result on
 * screen says it in (`runtime.freshness.*`). Those reads reach the reader
 * past the view's own findings, so each says it where its answer is shown.
 *
 * Nothing for data the source confirmed `current`, nor where nothing was read.
 */
export function FreshnessNote({
  freshness,
  slot,
}: {
  freshness: ReadFreshness | undefined;
  /** The `data-slot` of the note, by where it stands. */
  slot: string;
}) {
  const messages = useViewMessages();
  const found = freshnessIssue(freshness ?? null);
  if (!found) return null;
  return (
    <LineAlert
      tone="warning"
      frame="bare"
      data-slot={slot}
      data-code={found.code}
    >
      <AlertTitle>{messages.issue(found)}</AlertTitle>
    </LineAlert>
  );
}
