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
 * What the view says about itself: what failed, what is still on screen, and
 * whether something is running right now.
 */
export const statusMessages = {
  // A status strip's fold while its findings are folded: it opens all of
  // them, none of which the title says, so it counts them rather than
  // calling them "more" — 「条件要先修正（1 项）」 beside 「还有 1 项」 read as
  // two findings where there was one (second review R1-P1-5).
  'label.status.show': 'Show {count}',
  // Said once the findings are open: the button still folds them away.
  'label.status.less': 'Show less',
  // The busy announcement. `components/spinner.tsx` is vendored and hardcodes
  // `aria-label="Loading"`, so every call site hands it this instead — the
  // seam is sewn where the component is used.
  'label.status.loading': 'Loading',
  // Said out loud when a query starts, by the one live region of the
  // surface it started on. The spinner beside the refresh control says the
  // same thing to whoever can see it; this is the other channel.
  'label.status.querying': 'Running the query',
  // A command's outcome, then the count of the refresh it asked for: one
  // sentence, so the second does not replace the first.
  'label.status.then': '{first}; {then}',
  // What an analysis query landed with; the record view's rows say their
  // pagination sentence instead.
  'label.status.groups': '{count} groups',
  'label.status.groups-one': '1 group',
  // The way out of the one error the strip says outright: the columns are
  // what a record view's own findings are nearly always about — a column
  // the definition no longer has, one pinned where it may not be — and the
  // panel that fixes them is the one the toolbar opens. It names the panel
  // rather than the fix, because the fix is the reader's to choose.
  'label.status.open-columns': 'Open column settings',
  // The error strip's way out of a config that will not run, by what the
  // first error is about (`configRemedy`): a panel to open, or one press.
  'label.status.open-sort': 'Open sort settings',
  'label.status.open-card': 'Open card settings',
  'label.status.use-page-size': 'Show {size} per page',
  'label.status.use-layout': 'Switch to {layout}',
  'label.query.failed': 'The query failed',
  'label.query.forbidden': 'No permission',
  // A failed query does not clear the table: what is on screen is the last
  // result that did come back, and saying so is the only way to know. It is
  // said on the failure's own line, after the failure (`{error}`).
  'label.query.stale': '{error} · Showing the last successful result',
  // The rows on screen were fetched under the conditions before the change
  // that just failed: not only older, but the answer to another question.
  'label.query.stale-conditions':
    '{error} · Showing the result from before the conditions changed',
  'label.query.retry': 'Try again',
  'label.write.conflict': 'Someone else saved this view first',
  // Said of the write it was (R2-100): what was asked, and that it may have
  // gone through — no answer is not a failure.
  'label.write.unknown':
    '{what} got no answer; it may already have gone through',
  'label.write.action.save': 'Saving',
  'label.write.action.create': 'Saving as new',
  'label.write.action.rename': 'Renaming',
  'label.write.action.changeAudience': 'Changing who can see it',
  'label.write.action.delete': 'Deleting',
  'label.write.action.preferences': 'Saving your preferences',
  // Mid-sentence noun forms for pending-write and read-only refusals (#9970).
  'label.write.noun.save': 'save',
  'label.write.noun.create': 'create',
  'label.write.noun.rename': 'rename',
  'label.write.noun.changeAudience': 'visibility change',
  'label.write.noun.delete': 'delete',
  'label.write.noun.preferences': 'preferences save',
  'label.image.failed': 'This image could not be loaded',
  // An image that is a link and has no words of its own still needs a name.
  'label.image.link': 'Open the linked page',
} satisfies Record<string, string>;
