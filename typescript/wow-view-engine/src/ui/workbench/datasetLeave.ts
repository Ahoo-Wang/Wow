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
  createContext,
  useCallback,
  useContext,
  useLayoutEffect,
  useRef,
} from 'react';

/** Runs `next` immediately when clean, or asks the leave guard first. */
export type LeaveRequest = (next: () => void) => void;

/** Registers an open workbench's `leave.request` with an enclosing `DatasetWorkbench`. */
export type RegisterDatasetLeave = (request: LeaveRequest) => () => void;

/**
 * Internal channel by which an open `DataWorkbench` hands its `leave.request`
 * up to `DatasetWorkbench`, so changing datasets or returning to Data Plaza
 * obeys the same leave guard as switching views inside one dataset without
 * adding a public prop to `DataWorkbenchProps`.
 */
export const DatasetLeaveContext = createContext<RegisterDatasetLeave | null>(
  null,
);

/** Holds the active workbench's leave guard for an enclosing `DatasetWorkbench`. */
export function useDatasetLeaveGate(): {
  register: RegisterDatasetLeave;
  request: LeaveRequest;
} {
  const ref = useRef<LeaveRequest | null>(null);
  const register = useCallback<RegisterDatasetLeave>(guard => {
    ref.current = guard;
    return () => {
      if (ref.current === guard) ref.current = null;
    };
  }, []);
  const request = useCallback<LeaveRequest>(proceed => {
    const guard = ref.current;
    if (guard) guard(proceed);
    else proceed();
  }, []);
  return { register, request };
}

/** Registers the active workbench's leave guard while mounted inside a `DatasetWorkbench`. */
export function useRegisterDatasetLeave(request: LeaveRequest): void {
  const register = useContext(DatasetLeaveContext);
  useLayoutEffect(() => {
    if (!register) return;
    return register(request);
  }, [register, request]);
}
