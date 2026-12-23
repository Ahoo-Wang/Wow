---
name: Ask the owner
about: A decision AGENTS.md leaves to the owner, asked before the pull request
title: "[Decision] "
labels: question
assignees: Ahoo-Wang
---

<!--
Only for what "Ask the owner first" in AGENTS.md lists; decide the rest yourself. Every part is needed.
This issue is public: no name, code or data of a real business and no secret. A security hole goes where SECURITY.md says.
Open the pull request after the answer; trying out and measuring need none.
-->

## Decision

What is to be decided, in one or two sentences, and which entry of the list it is.

## Impact

Whom it reaches, as a number measured in existing services (services, handlers, stored records), and how it was counted: the search, a control that had to hit, and the second count someone else made in another way. If you cannot reach the services, write "not measured".

## Cost

What it takes to build and to keep, who pays (at build time, at start, on every command, on every pull request), and whether it can be undone.

## Gain

What gets better, and what goes wrong if nothing is done.

## Way out

Fix it, refuse it and say what to change, declare it unsupported, or promise less. Name the ones you turned down, and why.

## Earlier decision

The decision this changes, with its page and heading, its issue or its number. If you found none, the words you searched for in `documentation/designs/` and the issues.

## Recommendation

What you would do, so that a "yes" is enough of an answer.

## Answer

To be filled in by the session that hears it: what the owner decided and when, in English and not as a quotation. That session takes the assignee off, so that an open issue without one is a decision waiting to be carried out; searches the whole repository for the old words with `git grep`; and lists each place here as a checkbox. The issue closes when the last one is merged.
