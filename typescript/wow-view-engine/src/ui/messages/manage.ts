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
 * The view manager.
 *
 * Renaming and deleting are keyed apart from the save commands although two
 * of them read the same: these are the accessible names of icon buttons on a
 * row, and a translation may well need a different word for "rename this one"
 * than for "rename what is open".
 */
export const manageMessages = {
  'label.manage.open': 'Manage views',
  'label.manage.heading': 'Manage views',
  'label.manage.description':
    'Rename, reorder and delete views, and choose which one opens first.',
  'label.manage.default': 'Default',
  // The manager's two tabs where the dataset's wording may be edited (D91).
  'label.manage.tab.views': 'Views',
  'label.manage.tab.wording': 'Wording',
  'label.wording.description':
    "What readers call this dataset, its records and its fields. An empty box keeps the dataset's own word; a change reaches every reader, in views opened after it.",
  'label.wording.title': 'Title',
  'label.wording.noun': 'A record is called',
  'label.wording.fields': 'Fields',
  'label.wording.field.label': 'Name of {field}',
  'label.wording.field.shown': 'Show {field}',
  'label.wording.field.up': 'Move {field} up',
  'label.wording.field.down': 'Move {field} down',
  'label.wording.save': 'Save wording',
  'label.wording.saved': 'Saved. Views opened from now on read the new words.',
  'label.wording.failed': 'The wording could not be saved. Try again.',
  'label.wording.failed.unavailable':
    'The wording may have been saved, but no answer came back. Save again to retry the same request.',
  'label.wording.failed.conflict':
    'Somebody saved newer wording first. Reload to read it before saving again.',
  // What is to become of a view, as against where it sits in the list — the
  // latter is the handle a row is dragged by, which needs no group of its own.
  // Named after the view, as a panel's menu is: a manager is a list of these
  // groups, and a reader tabbing into one hears which view it acts on before
  // the buttons' short names (「改名」「删除」) say what.
  'label.manage.view-group': 'Actions for “{title}”',
  'label.manage.set-default': 'Open this one first',
  'label.manage.unset-default': 'Stop opening this one first',
  // Where a view sits in the list. The order is the user's, and it is made by
  // carrying a row rather than by clicking it up one step at a time; the
  // keyboard says the same thing on the same handle.
  'label.manage.drag': 'Reorder {title}',
  'label.manage.moved': '{title} moved to position {index} of {total}',
  'label.manage.picked': '{title} picked up',
  'label.manage.cancelled': 'Move cancelled; {title} stayed where it was',
  'label.manage.rename': 'Rename',
  // The field itself, which is one of many in a list: named after the view
  // it belongs to, because "Title" is the same answer on every row.
  'label.manage.rename-of': 'Rename {title}',
  'label.manage.rename-confirm': 'Save the title',
  'label.manage.rename-cancel': 'Keep the title',
  'label.manage.delete': 'Delete',
  // Moving a view to the other audience in place (D18 item 10): the button
  // says the audience it goes to, and the line read out once it has landed
  // says where it is now — it is also drawn under the other group.
  'label.manage.share': 'Make shared',
  'label.manage.make-personal': 'Make personal',
  'label.manage.shared': '{title} is now shared',
  'label.manage.made-personal': '{title} is now personal',
  'label.manage.publish': 'Publish as a system view',
  'label.manage.published': '{title} is published as a system view',
  // A preference conflict that was reloaded keeps what the user meant and
  // puts it to them once more (design/management.md), so the button offers the write
  // again rather than a recovery of the one that lost.
  'label.manage.resubmit': 'Apply again',
  'label.manage.reload': 'Reload list',
} satisfies Record<string, string>;
