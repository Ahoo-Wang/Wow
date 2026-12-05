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
import { issue } from '../../filter/index.js';
import type { Issue } from '../../model/index.js';
import type { WriteState } from '../../runtime/index.js';
import type { AsideWrite, RecoveredWrite } from '../../react/index.js';
import { OutcomeActions, RefusalLine } from '../kit/OutcomeActions.js';

/**
 * The line for a write of the open view that its band does not show
 * (`SaveCommands.aside`, #8104): 重试 and 放弃 for an `unknown`, and the
 * sentence with 知道了 for an answer the engine has already let go of. The
 * band draws it under the view's own line, and 放进仪表盘's dialog draws it
 * in place, naming the board (`what`).
 */
export function AsideOutcome({
  aside,
  pending,
  what,
  onRecovered,
}: {
  aside: AsideWrite;
  pending: boolean;
  what?: string;
  /** Told what a retry answered, once it landed. */
  onRecovered?(result: RecoveredWrite, write: WriteState): void;
}) {
  const { state } = aside;
  if (state.kind === 'unknown')
    return (
      <OutcomeActions
        state={state}
        pending={pending}
        what={what}
        actions={{
          retry: () => {
            void aside
              .retry()
              .then(result => result.landed && onRecovered?.(result, state));
          },
          leave: () => aside.abandon(),
        }}
      />
    );
  return (
    <RefusalLine
      issue={settledIssue(state)}
      disabled={pending}
      onDismiss={() => aside.abandon()}
    />
  );
}

/**
 * The sentence for an outcome let go of as it came. A conflict offers no
 * overwrite here: an add would put back the board as it was read before the
 * other save, and drop that save; pressing again reads the board afresh.
 */
function settledIssue(state: WriteState): Issue {
  if (state.kind === 'rejected') return state.issue;
  return state.payload.action === 'save' &&
    state.payload.addedPanel !== undefined
    ? issue('view.addToDashboard.conflict', [])
    : issue('view.write.conflict', []);
}
