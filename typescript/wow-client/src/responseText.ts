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
 * The text of a copy of `response`'s body, or a rejection once `signal` aborts
 * (internal): a supported fetcher may leave the body open then, and a server
 * that stalls would hold the caller until the connection times out. The body
 * is let go at once. With a `signal` aborted before, what of the body has come
 * is read, and no more is waited for.
 *
 * A module of its own: every entry that reads a problem loads it, and not the
 * bound of a command (`answerBound.ts`) with it.
 *
 * @param response - The response, whose own body is left unread
 * @param signal - What ends the reading
 */
export async function readResponseText(
  response: Response,
  signal: AbortSignal | undefined,
): Promise<string> {
  const copy = response.clone();
  if (!signal || !copy.body) return copy.text();
  try {
    const ending = signal.aborted ? AbortSignal.timeout(0) : signal;
    return await new Response(
      copy.body.pipeThrough(new TransformStream(), { signal: ending }),
    ).text();
  } catch (error) {
    // The copy was cancelled; the connection stays open until both are.
    response.body?.cancel(error).catch(() => undefined);
    throw error;
  }
}
