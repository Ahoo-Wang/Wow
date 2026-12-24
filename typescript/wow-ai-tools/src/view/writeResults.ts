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
 * What a host's own action runner and form answer of a write they sent.
 */

import type { RecordKey } from '@ahoo-wang/wow-view-engine';
import type { ToolJsonValue } from '../core/contract.js';

/**
 * Outcome returned by `WorkbenchActionProvider.runAction`.
 * @experimental
 */
export type WorkbenchActionRunResult =
  | {
      readonly ok: true;
      readonly kind: 'completed';
      readonly message?: string;
      readonly succeededKeys?: readonly RecordKey[];
      readonly failed?: readonly {
        readonly key: RecordKey;
        readonly reason: string;
      }[];
      /** Sent, with no answer that says whether they took it: to be checked, not sent again. */
      readonly unknown?: readonly {
        readonly key: RecordKey;
        readonly reason: string;
      }[];
    }
  | {
      readonly ok: true;
      readonly kind: 'opened_form';
      readonly formId: string;
      readonly title: string;
      readonly message?: string;
    }
  | {
      readonly ok: false;
      /** `'outcome_unknown'`: sent, with no answer that says whether it took. */
      readonly code:
        'not_found' | 'disabled' | 'refused' | 'failed' | 'outcome_unknown';
      readonly message: string;
    };

/**
 * Structured outcome returned by `FormToolHandle.submit`.
 * @experimental
 */
export type FormSubmitResult =
  | {
      readonly ok: true;
      readonly commandId?: string;
      readonly aggregateId?: string;
      readonly message?: string;
      readonly data?: ToolJsonValue;
    }
  | {
      readonly ok: false;
      /**
       * `'aborted'`: stopped before it was sent, or before it was sent for
       * every record (`data` says for which it was done).
       * `'outcome_unknown'`: sent, with no answer that says whether it took,
       * one stopped after it was sent too.
       */
      readonly code:
        | 'validation_failed'
        | 'conflict'
        | 'forbidden'
        | 'not_found'
        | 'rejected'
        | 'aborted'
        | 'failed'
        | 'outcome_unknown';
      readonly message: string;
      readonly fieldErrors?: Readonly<Record<string, string>>;
      readonly formErrors?: readonly string[];
      /** What is known of the records it was for, where there are several. */
      readonly data?: ToolJsonValue;
    };
