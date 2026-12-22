#!/usr/bin/env bash
#
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#      http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

# What PR Safety (.github/workflows/pr-safety.yml) refuses on every pull request:
#
#   - a mass deletion, and a dependency update that deletes files (check_safety);
#   - a rule file or a design page that grows over its limit (SIZE_LIMITS);
#   - a body whose review line says less than CONTRIBUTING.md, "Who reviews", asks for (the lists of paths below).
#
#   GH_REPO=<owner/name> PR_NUMBER=<n> bash .github/scripts/pr-safety.sh
#
# It runs on pull_request_target, from the base commit's copy of this file, and reads the pull request from GitHub's API
# alone: the pull request's code is never checked out or run. Its paths and its body are data from outside. They stay in
# JSON and in quoted variables, jq alone reads them, and what is printed of them is escaped first, so that no path or
# body becomes a command of the shell or of the runner.

set -euo pipefail

# ---- Who reviews: which paths ask for which level ----
#
# Each entry is a regular expression over a path, old and new names alike. pr-safety.test.mjs holds each to a file that
# exists, so a directory that moves takes its entry along. What a path does not show, the author raises by hand; an entry
# that asks for a review nobody needs is corrected here, with the pull requests it stopped.

# Published main code (AGENTS.md, "How we work"): its added and deleted lines are counted.
PUBLISHED_MAIN=(
  '^(api|core|backends|query|edge|compiler|host|extensions|migration|platform)/.+/src/main/'
  '^platform/(console-kit|.+/console)/src/'
  '^typescript/wow-[^/]+/src/'
)
QUICK_ABOVE=100
DEEP_ABOVE=300

# Cannot be taken back: stored structures, message formats, REST.
IRREVERSIBLE=(
  # What a store or a broker holds; the same files hold their queries, leases and retries.
  '^backends/[^/]+/src/main/'
  '^migration/[^/]+/src/main/'
  # The records and texts that are stored, sent or answered.
  '^api/api/src/main/.+/api/(aggregate|ledger|lifecycle|problem|result|schedule|wire)/'
  '^core/spi/src/main/.+/spi/(id|json|ledger|log|reservation|schema|sink|snapshot|state|store|subscription|timer|transport|wait|wire)/'
  # The contract a service publishes, and what may change in it.
  '^api/(manifest|query-api)/src/main/'
  '^compiler/manifest-tools/src/main/'
  '^platform/.+/manifest/baseline\.json$'
  # REST.
  '^edge/(client|http|openapi)/src/main/'
)

# The same from 10.0.0 on: the SPI, the published API and the configuration keys. gradle.properties says when.
IRREVERSIBLE_FROM_10_0_0=(
  '^core/spi/src/main/'
  '/api/[^/]+\.api$'
  '^typescript/wow-[^/]+/test/(api|surface)/'
  '^(extensions|host|platform)/.+/spring-configuration-metadata\.json$'
  '^host/spring-boot/src/main/.+Properties\.kt$'
)

# Goes wrong unseen: a wrong answer looks like a right one.
UNSEEN=(
  # Access and masking.
  '^api/api/src/main/.+/api/(access|caller|read)/'
  '^compiler/compiler/src/main/.+/Access[^/]*\.kt$'
  '^core/spi/src/main/.+/spi/(access|auth|call|read|tenant)/'
  '^edge/cosec/src/main/'
  '^extensions/gateway-affinity/src/main/'
  '^host/spring-boot/src/main/.+/(query|security)/'
  # Queries, statistics and the analytics catalog.
  '^platform/analytics/.+/src/main/'
  '^query/query/src/main/'
  '^typescript/wow-client/src/'
  '^typescript/wow-view-engine/src/(analysis|filter)/'
  # Concurrency, retries, leases and cancellation.
  '^core/(kernel|reactor|runtime)/src/main/'
)

# Workflows that publish or hold a secret. pr-safety.test.mjs finds them in the workflows and holds this entry to them.
PUBLISHING_WORKFLOWS=(
  '^\.github/workflows/(chart-deploy|documentation-deploy|gitee-sync|image-deploy|package-deploy|renovate)\.yml$'
)

# Rulers: limits, coverage exclusions, exception lists, check scripts.
RULERS=(
  '^\.github/(scripts/|[^/]+\.json$)'
  '^scripts/'
  '^codecov\.yml$'
  '^config/detekt/'
  '^documentation/designs/exceptions\.md$'
  '^test/(architecture|mutations)/'
  '^typescript/[^/]+/scripts/'
  '(^|/)(\.prettierignore|eslint\.config\.js|size-budget\.json|vitest\.config\.ts)$'
  '/detekt-purity\.yml$'
)

# Other CI, build and deployment.
CI_BUILD_DEPLOYMENT=(
  '^\.github/(?!ISSUE_TEMPLATE/|PULL_REQUEST_TEMPLATE$|release-notes/|CODEOWNERS$)'
  '^(bom|build-logic|config|deploy|gradle)/'
  '\.gradle\.kts$'
  '^(gradle\.properties|gradlew|gradlew\.bat|package\.json|pnpm-lock\.yaml|pnpm-workspace\.yaml|renovate\.json|tsconfig\.base\.json)$'
  '^(platform|typescript)/.+/(package\.json|tsconfig[^/]*\.json|vite\.config\.ts)$'
  '(^|/)(Dockerfile[^/]*|\.dockerignore)$'
)

# What no list but the rulers counts: tests and stories beside their source, generated code, and documents, which an API
# report (*.api.md) is not.
NOT_COUNTED=(
  '\.(test|spec|stories)\.[a-z]+$'
  '/generated/'
  '(?<!\.api)\.md$'
)

# ---- How large a rule file or a design page may be ----
#
# "<bytes> <regular expression over the path>"; the first that matches counts. A tool cuts off what is longer: Codex
# reads 32 KiB from the root down to the directory it works in (16 + 8 + 8), Antigravity 24,000 bytes of a file.
SIZE_LIMITS=(
  # No limit while typescript/wow-view-engine/test/agentsStructure.test.ts asks it for a line with every new source file:
  # a limit would stop whoever adds one. The entry goes with that test (pr-safety.test.mjs).
  '1000000 ^typescript/wow-view-engine/AGENTS\.md$'
  '16384 ^(AGENTS|CONTRIBUTING|RELEASING)\.md$'
  '16384 ^(typescript/RELEASING|test/benchmarks/README)\.md$'
  '8192 /AGENTS\.md$'
  '6144 ^documentation/designs/constitution\.md$'
  '4096 ^documentation/designs/(exceptions|README)\.md$'
  '26624 ^documentation/designs/principles\.md$'
  '20480 ^documentation/designs/[0-9]{2}-[^/]+\.md$'
)

# A maintainer applies this label by hand, after a review confirms the removal
# is deliberate. It lifts the 10% rule and nothing else.
ALLOW_LARGE_REMOVAL_LABEL=allow-large-removal

check_safety() {
  local dependency_pr=$1
  local removed_files=$2
  local changed_files=$3
  local base_files=$4
  local inspected_files=$5
  local allow_large_removal=${6:-false}

  if [[ $dependency_pr == true && $removed_files -gt 0 ]]; then
    printf '::error::Dependency PRs must not delete tracked files (%s deleted).\n' "$removed_files" >&2
    return 1
  fi
  if (( changed_files > 3000 )); then
    printf '::error::PR changes %s files; GitHub only exposes the first 3000 files for inspection.\n' "$changed_files" >&2
    return 1
  fi
  if (( inspected_files != changed_files )); then
    printf '::error::GitHub returned %s of %s changed files; refusing to inspect incomplete PR data.\n' \
      "$inspected_files" "$changed_files" >&2
    return 1
  fi
  if (( base_files == 0 )); then
    printf '::error::Base tree unexpectedly contains no tracked files.\n' >&2
    return 1
  fi
  if (( removed_files * 10 > base_files )); then
    if [[ $allow_large_removal == true ]]; then
      printf '::warning::PR removes more than 10%% of the repository (%s removed; base=%s); allowed by the %s label.\n' \
        "$removed_files" "$base_files" "$ALLOW_LARGE_REMOVAL_LABEL"
      write_summary "$removed_files" "$base_files"
      return 0
    fi
    printf '::error::PR removes more than 10%% of the repository (%s removed; base=%s). A reviewed, deliberate removal is allowed by the %s label.\n' \
      "$removed_files" "$base_files" "$ALLOW_LARGE_REMOVAL_LABEL" >&2
    return 1
  fi
}

write_summary() {
  local removed_files=$1
  local base_files=$2

  [[ -n ${GITHUB_STEP_SUMMARY:-} ]] || return 0
  printf '### PR Safety: large removal allowed\n\nThis PR removes %s of %s tracked files, more than 10%% of the repository. The `%s` label allows it; every other PR Safety rule still applies.\n' \
    "$removed_files" "$base_files" "$ALLOW_LARGE_REMOVAL_LABEL" >>"$GITHUB_STEP_SUMMARY"
}

count_tree_files_response() {
  local tree_sha=$1
  local response=$2

  if ! jq -e '.truncated == false and (.tree | type == "array")' >/dev/null <<<"$response"; then
    printf '::error::GitHub returned an incomplete tree for %s.\n' "$tree_sha" >&2
    return 1
  fi
  jq -r '[.tree[] | select(.type == "blob")] | length' <<<"$response"
}

json_list() {
  jq -cn '$ARGS.positional' --args "$@"
}

# What the jq programs below share: a path is cleaned where it comes in, since a control character would end a line, and
# a message is escaped where it goes out, so that nothing in it ends the workflow command or is decoded by it.
JQ_COMMON='
  def cleaned: gsub("[[:cntrl:]]"; "?");
  def escaped: gsub("%"; "%25") | gsub("\r"; "%0D") | gsub("\n"; "%0A");
'

# Reads the changed files as GitHub answers them, [{filename, previous_filename, status, ...}], and writes those with a
# size limit: [{path, before, limit}]. `before` is the name it had, or null for a file that had no limit.
limited_files() {
  jq -c --argjson limits "$(json_list "${SIZE_LIMITS[@]}")" "$JQ_COMMON"'
    ($limits | map(capture("^(?<bytes>[0-9]+) (?<path>.+)$"))) as $limits
    | def limit: . as $path | first($limits[] | select(.path as $re | $path | test($re)) | .bytes | tonumber) // null;
    [ .[]
      | select(.status != "removed")
      | (.filename | cleaned) as $path
      | ((.previous_filename // .filename) | cleaned) as $before
      | ($path | limit) as $limit
      | select($limit != null)
      | {path: $path, before: (if ($before | limit) == null then null else $before end), limit: $limit}
    ]'
}

# Reads [{path, limit, before, base, head}], a file's bytes at the merge base, on the base branch and in the pull
# request, and writes an error for each that this pull request makes larger and that ends over its limit. A file already
# over it stops nobody else, and may shrink step by step.
size_errors() {
  jq -r "$JQ_COMMON"'
    .[]
    | if .head == null then
        "GitHub gave no size for \(.path), so nothing says that it holds its limit. Re-run this check."
      else
        ((.base // 0) + .head - (.before // 0)) as $after
        | select(.head > (.before // 0) and $after > .limit)
        | "\(.path) may have \(.limit) bytes, and this pull request takes it from \(.base // 0) to \($after). "
          + "Take at least \($after - ([.limit, .base // 0] | max)) out of it here: what a check already holds, or what another page already says."
      end
    | "::error title=PR Safety: size::" + escaped'
}

# Reads pull requests, {files, body, bot}, and writes for each which review it asks for and whether its body has it:
# {level, lines, verdict, message}. The verdict is pass, lowered or refused. The argument is the version of the base.
review_verdict() {
  local version=$1
  local irreversible=("${IRREVERSIBLE[@]}")
  if [[ $version != 10.0.0-* ]]; then
    irreversible+=("${IRREVERSIBLE_FROM_10_0_0[@]}")
  fi

  jq -c \
    --argjson published "$(json_list "${PUBLISHED_MAIN[@]}")" \
    --argjson irreversible "$(json_list "${irreversible[@]}")" \
    --argjson unseen "$(json_list "${UNSEEN[@]}")" \
    --argjson publishing "$(json_list "${PUBLISHING_WORKFLOWS[@]}")" \
    --argjson rulers "$(json_list "${RULERS[@]}")" \
    --argjson ci "$(json_list "${CI_BUILD_DEPLOYMENT[@]}")" \
    --argjson skipped "$(json_list "${NOT_COUNTED[@]}")" \
    --argjson quick_above "$QUICK_ABOVE" \
    --argjson deep_above "$DEEP_ABOVE" \
    "$JQ_COMMON"'
    def joined: map("(?:\(.))") | join("|");
    ($skipped | joined) as $skipped
    | def on($list): ($list | joined) as $re | any(.names[]; test($re));
    def counted_on($list): ($list | joined) as $re | any(.names[]; test($re) and (test($skipped) | not));
    def listed: (.[:5] | join(", ")) + (if length > 5 then " and \(length - 5) more" else "" end);
    def rank: {none: 0, quick: 1, deep: 2}[.];

    # The review lines of a body, without what an HTML comment hides: the template explains the line in one.
    def review_lines:
      split("<!--") | .[0] + (.[1:] | map(split("-->")[1:] | join("-->")) | join(""))
      | [ split("\n")[]
          | capture("^[\\s>*_`-]*review[*_`]*:[\\s*_`]*(?<level>deep|quick|none)\\b(?<rest>.*)$"; "i")
          | (.level | ascii_downcase) as $level
          | .rest as $rest
          | {level: $level, text: ("Review: " + $level + ($rest | cleaned) | .[:120])}
            + if $level == "none" then
                {why: $rest, findings: 0, complete: ($rest | test("[^\\W_]{2}") and (test("^\\W*why\\W*$") | not))}
              else
                (($rest | capture("^[^0-9A-Za-z]+[0-9a-f]{7,40}[^0-9A-Za-z]+(?<findings>[0-9]+)\\b(?<why>.*)$"; "i"))
                  // {why: "", findings: null})
                | {why, findings: (.findings | tonumber? // 0), complete: (.findings != null)}
              end
        ];
    # The one reason that lowers a level. Whoever writes it says "only"; whether it is true, the patrol reads.
    def only_a_move:
      test("^\\W*(?=.*\\b(only|just|pure|purely)\\b)((only|just|pure|purely|an?|the)\\s+)*(moves?|renames?|comments?)\\b"; "i");

    . as $pr
    | [ .files[]
        | {names: ([.filename, (.previous_filename // empty)] | map(cleaned)), lines: (.additions + .deletions)}
      ] as $files
    | [$files[] | select(counted_on($published))] as $main
    | ($main | map(.lines) | add // 0) as $lines
    | [ {
          level: (if $lines > $deep_above then "deep" elif $lines > $quick_above then "quick" else "none" end),
          why: "\($lines) changed lines of published main code, most of them in",
          files: ($main | sort_by(-.lines))
        },
        {
          level: "quick", why: "what cannot be taken back (stored structures, message formats, REST)",
          files: [$files[] | select(counted_on($irreversible))]
        },
        {
          level: "quick", why: "what goes wrong unseen (access, queries, concurrency)",
          files: [$files[] | select(counted_on($unseen))]
        },
        # A dependency bot is exempt for what it updates. Its branch name is all that tells it, so main code on such a
        # branch is judged as on any other.
        (select($pr.bot | not)
          | {
              level: "deep", why: "a workflow that publishes or holds a secret",
              files: [$files[] | select(counted_on($publishing))]
            },
            {
              level: "quick", why: "a ruler (a limit, a coverage exclusion, an exception list, a check script)",
              files: [$files[] | select(on($rulers))]
            },
            {
              level: "quick", why: "CI, build or deployment",
              files: [$files[] | select(counted_on($ci) and (on($rulers) or on($publishing) | not))]
            })
        | select(.level != "none" and (.files | length > 0))
      ] as $asks
    | ($asks | map(.level) | max_by(rank) // "none") as $level
    | (($pr.body // "") | review_lines) as $given
    | [$given[] | select(.complete and (.why | only_a_move))] as $lowering
    # A quick review with a finding of medium or above becomes a deep one.
    | any($given[]; .level == "quick" and .findings > 0) as $found
    | (if $level == "quick" and $found then "deep" else $level end) as $needed
    | {
        level: $level,
        lines: $lines,
        verdict: (
          if any($given[]; .complete and (.level | rank) >= ($needed | rank)) or $level == "none" then "pass"
          elif $lowering != [] then "lowered"
          else "refused" end)
      }
    | .message = (
        ([$asks[] | select(.level == $level) | "- \(.why): \(.files | map(.names[0]) | listed)"] | join("\n")) as $because
        | if .verdict == "pass" then ""
          elif .verdict == "lowered" then
            "The body lowers a \($level) review: \"\($lowering[0].text)\". That holds only for a pure move, a rename or comments, and the patrol reads each. What asks for the \($level) one:\n\($because)"
          else
            "This change asks for a \($level) review (CONTRIBUTING.md, \"Who reviews\"):\n\($because)\n"
            + (if $given == [] then "Its body has no review line."
               elif $needed != $level then "Its body says \"\($given[-1].text)\": a quick review that finds something of medium or above becomes a deep one."
               elif $given[-1].complete then "Its body says \"\($given[-1].text)\", which is less."
               elif $given[-1].level == "none" then "Its body says \"\($given[-1].text)\", without why."
               else "Its body says \"\($given[-1].text)\", without the commit that was read and the number of findings." end)
            + "\nHave a session or person that did not write it "
            + (if $needed == "deep" then "read every line, each failure path and each order of steps"
               else "read the diff, search the repository for the same pattern and answer whether the rule is right, which place was missed and whether the tests would turn red" end)
            + ". Post the report here, and write in the body:\n"
            + "Review: \($needed) <commit that was read> <number of findings of medium or above>\n"
            + "If the change is only a move, a rename or comments, write instead:\nReview: none only a move"
          end)'
}

expect_exit() {
  local name=$1
  local expected=$2
  shift 2

  local actual
  if "$@" >/dev/null 2>&1; then
    actual=0
  else
    actual=$?
  fi
  if (( actual != expected )); then
    printf 'FAIL: %s (expected %s, got %s)\n' "$name" "$expected" "$actual" >&2
    return 1
  fi
}

# A PR over the 10% rule with the label passes, warns and writes the job summary.
expect_large_removal_allowed() {
  local name=$1
  local removed_files=$2
  local base_files=$3

  local summary output
  summary=$(mktemp)
  if ! output=$(GITHUB_STEP_SUMMARY=$summary \
      check_safety false "$removed_files" "$removed_files" "$base_files" "$removed_files" true 2>&1) \
    || [[ $output != '::warning::'*"($removed_files removed; base=$base_files)"*"$ALLOW_LARGE_REMOVAL_LABEL"* ]] \
    || ! grep -qF "removes $removed_files of $base_files tracked files" "$summary" \
    || ! grep -qF "\`$ALLOW_LARGE_REMOVAL_LABEL\`" "$summary"; then
    printf 'FAIL: %s\n' "$name" >&2
    rm -f "$summary"
    return 1
  fi
  rm -f "$summary"
}

# A PR under the 10% rule passes in silence, label or not.
expect_silent_pass() {
  local name=$1
  shift

  local summary output
  summary=$(mktemp)
  if ! output=$(GITHUB_STEP_SUMMARY=$summary check_safety "$@" 2>&1) || [[ -n $output || -s $summary ]]; then
    printf 'FAIL: %s\n' "$name" >&2
    rm -f "$summary"
    return 1
  fi
  rm -f "$summary"
}

if [[ ${1:-} == '--self-test' ]]; then
  # The job's own summary is not a place for test output.
  unset GITHUB_STEP_SUMMARY
  failures=0
  expect_exit 'normal dependency update passes' 0 check_safety true 0 2 2834 2 || ((failures += 1))
  expect_exit 'dependency update cannot delete files' 1 check_safety true 1 2 2834 2 || ((failures += 1))
  expect_exit 'ordinary PR cannot remove over ten percent of the repository' 1 check_safety false 284 284 2834 284 || ((failures += 1))
  expect_exit 'ordinary small deletion passes' 0 check_safety false 1 1 2834 1 || ((failures += 1))
  expect_exit 'base growth without removals passes' 0 check_safety false 0 1 3200 1 || ((failures += 1))
  expect_exit 'PRs beyond GitHub file inspection limit fail closed' 1 check_safety false 0 3001 2834 3000 || ((failures += 1))
  expect_exit 'an empty base tree fails closed' 1 check_safety false 0 0 0 0 || ((failures += 1))
  expect_exit 'incomplete PR file pages fail closed' 1 check_safety false 0 2 2834 1 || ((failures += 1))
  expect_exit 'the label is off unless the PR has it' 1 check_safety false 2860 2860 9682 2860 false || ((failures += 1))
  expect_large_removal_allowed 'the label allows a deliberate removal over ten percent' 2860 9682 || ((failures += 1))
  expect_silent_pass 'the label says nothing about a small deletion' false 1 1 2834 1 true || ((failures += 1))
  expect_silent_pass 'a small deletion without the label says nothing' false 1 1 2834 1 false || ((failures += 1))
  expect_exit 'the label does not let a dependency update delete files' 1 check_safety true 1 2 2834 2 true || ((failures += 1))
  expect_exit 'the label does not let a dependency update delete over ten percent' 1 check_safety true 2860 2860 9682 2860 true || ((failures += 1))
  expect_exit 'the label does not lift the file inspection limit' 1 check_safety false 2860 3001 9682 3000 true || ((failures += 1))
  expect_exit 'the label does not accept incomplete PR file pages' 1 check_safety false 2860 2860 9682 1000 true || ((failures += 1))
  expect_exit 'the label does not accept an empty base tree' 1 check_safety false 5 5 0 5 true || ((failures += 1))
  expect_exit 'complete tree response passes' 0 count_tree_files_response test-tree '{"truncated":false,"tree":[]}' || ((failures += 1))
  expect_exit 'missing truncated flag fails closed' 1 count_tree_files_response test-tree '{"tree":[]}' || ((failures += 1))
  (( failures == 0 )) || exit 1
  printf 'PR safety self-test passed.\n'
  exit 0
fi

# The answer to the review line alone, without GitHub: pull requests on stdin, as review_verdict reads them. The tests ask
# it, and whoever wants to know what a change of the lists would have said of past pull requests.
if [[ ${1:-} == '--review' ]]; then
  review_verdict "${2:?the version of the base is required}"
  exit
fi

: "${GH_REPO:?GH_REPO is required}"
: "${PR_NUMBER:?PR_NUMBER is required}"

count_tree_files() {
  local response
  response=$(gh api "repos/${GH_REPO}/git/trees/$1?recursive=1")
  count_tree_files_response "$1" "$response"
}

# A file's bytes at the merge base, on the base branch and in the pull request. GraphQL takes each path as a variable,
# so that none becomes part of an address; a file that is not there answers null.
SIZES_QUERY='query($owner: String!, $name: String!, $before: String!, $base: String!, $head: String!) {
  repository(owner: $owner, name: $name) {
    before: object(expression: $before) { ... on Blob { byteSize } }
    base: object(expression: $base) { ... on Blob { byteSize } }
    head: object(expression: $head) { ... on Blob { byteSize } }
  }
}'

# Adds these bytes to `limited`. It is called as a plain command: inside "$(...)" bash drops `set -e`, and an answer that
# never came would read as no error.
measure_limited() {
  local base_ref=$1
  local head_sha=$2

  local compare base_sha merge_base count i path before sizes
  compare=$(gh api "repos/${GH_REPO}/compare/${base_ref}...${head_sha}?per_page=1" \
    --jq '{base: .base_commit.sha, before: .merge_base_commit.sha}')
  base_sha=$(jq -er '.base' <<<"$compare")
  merge_base=$(jq -er '.before' <<<"$compare")
  count=$(jq 'length' <<<"$limited")
  for ((i = 0; i < count; i++)); do
    path=$(jq -r --argjson i "$i" '.[$i].path' <<<"$limited")
    # A file that is new under its limit had no name before: the empty path is the root, which is no blob.
    before=$(jq -r --argjson i "$i" '.[$i].before // ""' <<<"$limited")
    sizes=$(gh api graphql -f owner="${GH_REPO%%/*}" -f name="${GH_REPO#*/}" -f query="$SIZES_QUERY" \
      -f before="$merge_base:$before" -f base="$base_sha:$before" -f head="$head_sha:$path")
    limited=$(jq -c --argjson i "$i" --argjson sizes "$sizes" \
      '.[$i] += ($sizes.data.repository | map_values(.byteSize))' <<<"$limited")
  done
}

pr=$(gh api "repos/${GH_REPO}/pulls/${PR_NUMBER}")
base_sha=$(jq -r '.base.sha' <<<"$pr")
changed_files=$(jq -r '.changed_files' <<<"$pr")
dependency_pr=$(jq -r \
  '(.head.ref | startswith("renovate/")) or any(.labels[]?; .name == "dependencies")' \
  <<<"$pr")
allow_large_removal=$(jq -r --arg label "$ALLOW_LARGE_REMOVAL_LABEL" \
  'any(.labels[]?; .name == $label)' <<<"$pr")
pr_files=$(gh api --paginate --slurp \
  "repos/${GH_REPO}/pulls/${PR_NUMBER}/files?per_page=100")
inspected_files=$(jq '[.[][]] | length' <<<"$pr_files")
removed_files=$(jq '[.[][] | select(.status == "removed")] | length' <<<"$pr_files")
base_files=$(count_tree_files "$base_sha")

printf 'PR safety: dependency=%s, changed=%s, removed=%s, base=%s, %s=%s\n' \
  "$dependency_pr" "$changed_files" "$removed_files" "$base_files" \
  "$ALLOW_LARGE_REMOVAL_LABEL" "$allow_large_removal"
check_safety "$dependency_pr" "$removed_files" "$changed_files" "$base_files" "$inspected_files" \
  "$allow_large_removal"

# From here on every file is known, and both answers are given at once.
files=$(jq -c 'add // []' <<<"$pr_files")
failed=false

limited=$(limited_files <<<"$files")
if [[ $limited != '[]' ]]; then
  # The base branch as it is now, since another pull request may have filled the file up; for one that is closed, as it
  # was, or its own change would be counted twice.
  measure_limited "$(jq -r 'if .state == "open" then .base.ref | @uri else .base.sha end' <<<"$pr")" \
    "$(jq -r '.head.sha' <<<"$pr")"
  too_large=$(size_errors <<<"$limited")
  if [[ -n $too_large ]]; then
    printf '%s\n' "$too_large"
    failed=true
  fi
fi

version=$(sed -n 's/^version=//p' "$(dirname "${BASH_SOURCE[0]}")/../../gradle.properties")
# Renovate runs under the owner's account, so a branch of its name in this repository, not a fork's, is what tells it.
review=$(printf '%s\n' "$pr" "$files" | jq -cn 'input as $pr | {
    files: input,
    body: $pr.body,
    bot: ($pr.head.repo.full_name == $pr.base.repo.full_name and ($pr.head.ref | test("^(renovate|dependabot)/")))
  }' | review_verdict "$version")
jq -r '"Review: asks for \(.level), \(.lines) changed lines of published main code, \(.verdict)"' <<<"$review"
case $(jq -r '.verdict' <<<"$review") in
  pass) ;;
  lowered) jq -r "$JQ_COMMON"'"::warning title=PR Safety: review::" + (.message | escaped)' <<<"$review" ;;
  *)
    jq -r "$JQ_COMMON"'"::error title=PR Safety: review::" + (.message | escaped)' <<<"$review"
    failed=true
    ;;
esac

[[ $failed == false ]]
