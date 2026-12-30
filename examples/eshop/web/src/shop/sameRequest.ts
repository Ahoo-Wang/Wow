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
  CommandRejectedError,
  mayHaveCommitted,
  newRequestId,
  retryOf,
  settlesCommand,
  WowProblemError,
  type CommandResult,
} from "@ahoo-wang/wow-client";

const BASKET_ITEM = "basket-item:";

/** The slot of the basket's checkout. */
export const CHECKOUT_SLOT = "checkout";

/** The slot of a product in the basket: adding it, changing its quantity, removing it. */
export function basketItemSlot(productId: string): string {
  return `${BASKET_ITEM}${productId}`;
}

/** The slot of an order's shipping, on whichever page it is pressed. */
export function shipSlot(orderId: string): string {
  return `ship:${orderId}`;
}

/** A request whose outcome is not known yet: what it says, when it opened, the id it was sent under, and its attempts. */
interface OpenRequest {
  readonly says: string;
  readonly openedAt: number;
  requestId: string;
  attempts: number;
  readonly active: Set<number>;
  unknownAfter: number;
}

/** One sending of a request, and what its answer makes of the request's id. */
export interface Attempt {
  /** The `Wow-Request-Id` to send it under. */
  readonly requestId: string;
  /** Monotonic order when this open request first began (used to scope `basketCheckedOut`). */
  readonly openedAt: number;
  /** Its outcome is known: the same press after it is another request. */
  settle(): void;
  /** Its outcome is unknown: the next press sends it again, under `requestId` when an answer named one. */
  keep(requestId?: string): void;
  /** `answer` is what it failed with: keeps the id, or is done with it, as `answer` says. */
  failed(answer: unknown, requestId?: string): void;
}

// region same-request
/**
 * A user's requests whose outcome is unknown, each at the slot of what it acts
 * on (`basket-item:mug`, `ship:SO-1`). A command whose answer was lost may
 * have been carried out: pressed again, it goes out under the same
 * `Wow-Request-Id`, and the service answers what it did the first time instead
 * of doing it twice. A request that says something else, or one after a known
 * outcome, takes a new id.
 *
 * The session holds them, not a page: leaving a page settles nothing.
 */
export class SameRequests {
  private readonly open = new Map<string, OpenRequest>();
  private nextOrder = 0;

  /** Whether the outcome of the request at `slot` is unknown. */
  isOpen(slot: string): boolean {
    return this.open.has(slot);
  }

  /**
   * Starts sending the request at `slot` that says `body`: under the open
   * one's id when that says the same, else under a new id, which replaces it.
   * Without a `body` it is the open one again, whatever that says. The slot
   * holds the id from now on, so a page that stops waiting loses nothing.
   */
  begin(slot: string, body?: unknown): Attempt {
    const earlier = this.open.get(slot);
    const says = body === undefined ? (earlier?.says ?? "") : JSON.stringify(body);
    const again = earlier?.says === says;
    const request: OpenRequest = again
      ? earlier
      : {
          says,
          openedAt: ++this.nextOrder,
          requestId: newRequestId(),
          attempts: 0,
          active: new Set<number>(),
          unknownAfter: 0,
        };
    const seq = ++request.attempts;
    request.active.add(seq);
    this.open.set(slot, request);
    // Another request may take the slot meanwhile; this one's answer says nothing of that.
    const holds = () => this.open.get(slot) === request;
    let finished = false;
    const finish = () => {
      if (finished) return false;
      finished = true;
      request.active.delete(seq);
      return true;
    };
    const hasLaterPending = () => {
      for (const other of request.active) {
        if (other > seq) return true;
      }
      return false;
    };
    const settle = () => {
      if (!finish()) return;
      if (holds() && !hasLaterPending() && request.unknownAfter <= seq) {
        this.open.delete(slot);
      }
    };
    const keep = (requestId?: string) => {
      if (!finish()) return;
      if (!holds()) return;
      request.unknownAfter = Math.max(request.unknownAfter, seq);
      if (!again && requestId) request.requestId = requestId;
    };
    return {
      requestId: request.requestId,
      openedAt: request.openedAt,
      settle,
      keep,
      failed: (answer, requestId) =>
        staysOpen(answer, again) ? keep(requestId) : settle(),
    };
  }

  /** Sends the request at `slot` that says `body`: `command` sends it, under the id it is given. */
  async send<R>(
    slot: string,
    body: unknown,
    command: (requestId: string) => Promise<R>,
  ): Promise<R> {
    const attempt = this.begin(slot, body);
    try {
      const answer = await command(attempt.requestId);
      attempt.settle();
      return answer;
    } catch (error) {
      attempt.failed(error);
      throw error;
    }
  }

  /**
   * Forgets the items' requests: the basket was checked out, so the same item
   * added to it again is another. When `openedAt` is given, only item requests
   * opened before or at that checkout are forgotten.
   */
  basketCheckedOut(openedAt?: number): void {
    for (const [slot, request] of [...this.open.entries()]) {
      if (
        slot.startsWith(BASKET_ITEM) &&
        (openedAt === undefined || request.openedAt <= openedAt)
      ) {
        this.open.delete(slot);
      }
    }
  }
}

/**
 * Whether the request that failed with `answer` is still open: nothing settled
 * it, and either it may have been carried out, by this attempt or by an
 * earlier one under its id (`again`), or the service asks for the same request.
 * A refusal of the only attempt carried nothing out.
 */
function staysOpen(answer: unknown, again: boolean): boolean {
  if (settlesCommand(answer)) return false;
  return again || mayHaveCommitted(answer) || asksForSameRequest(answer);
}
// endregion

/**
 * Whether what a request failed with asks for the same request again. What is
 * no answer does too: after the page's own abort, whether the command was
 * carried out is unknown.
 */
function asksForSameRequest(answer: unknown): boolean {
  if (answer instanceof WowProblemError) return answer.retry === "same-request";
  if (answer instanceof CommandRejectedError)
    return retryOf(answer.problem ?? problemOfCode(answer.code)) === "same-request";
  if (isResult(answer))
    return retryOf(problemOfCode(answer.error?.code)) === "same-request";
  return true;
}

function problemOfCode(code: string | undefined) {
  return { type: "", title: "", status: 0, code };
}

/** Whether `value` is a result, as a command's stream emits it. */
function isResult(value: unknown): value is CommandResult {
  return typeof value === "object" && value !== null && "hop" in value;
}
