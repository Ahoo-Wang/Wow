/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { armsOfRuns, walkRuns, walkShareRuns } from './bench-measure.mjs';
import { idleSuites } from './bench-idle-suites.mjs';
import { rawSuites } from './bench-raw.mjs';
import { sinkSuites } from './bench-sink.mjs';

/**
 * The suites of the `measure` kind, by name, on bench.mjs's arms: the access scale checks (the dataset's queries, the
 * walk's share and cost), the sink group (sinkSuites), the raw-driver ceilings (rawSuites) and what idle nodes cost
 * their store (idleSuites). bench.mjs spreads them into its SUITES where they stood.
 */
export function measureSuites({
  HEAD_PG,
  BASE_PG,
  HEAD_MONGO,
  BASE_MONGO,
  ACCESS_CLAIMS_PG,
  ACCESS_DATASET_PG,
  ACCESS_DATASET_JOINED_PG,
  ACCESS_DATASET_INLINED_PG,
}) {
  return {
    'access-dataset-ch': {
      group: 'access-dataset',
      kind: 'measure',
      measure: 'dataset-access',
      arms: [ACCESS_CLAIMS_PG, ACCESS_DATASET_PG],
      answers:
        "What an access policy costs a dataset query (D390 C4): one node's list page, count and aggregation of a dataset of 1,000,000 rows over 100,000 accounts on ClickHouse, without a policy of the account and with one whose predicate compares each account's current owner with an analyst's claims (a tenth of them), read by a semi-join on the Sink's `_state`.",
    },
    'access-dataset-ch-inlined': {
      group: 'access-dataset',
      kind: 'measure',
      measure: 'dataset-access',
      arms: [ACCESS_DATASET_JOINED_PG, ACCESS_DATASET_INLINED_PG],
      answers:
        "What inlined hidden `__access_*` columns on a catalog wide-table view save against a second `_state FINAL` semi-join (#10382): access-dataset-ch's list page, count and aggregation under the same account-owner policy, over `account_rows_joined` (same join + outer semi-join) against `account_rows_inlined` (same join + hidden `__access_a_*` columns), two rounds ABBA on one runner.",
    },
    'access-walk-share-pg': {
      group: 'access-walk',
      kind: 'measure',
      measure: 'walk',
      runs: walkShareRuns(HEAD_PG, BASE_PG),
      arms: armsOfRuns(walkShareRuns(HEAD_PG, BASE_PG)),
      answers:
        "Which share of the log store the access walk may take under live commands (X-77), on PostgreSQL: the data set's accounts of 10 streams each, written by a first node, then without their attributes walked by a second while 200 E1 deposits a second run; every deposit into an account that keeps its attributes and the store settled before each run, so the walk is the only stamping; the head's walk at each share against the baseline's at its default pace, between two runs of the baseline with nothing to walk (main's A/A band). The default is the largest share within the band.",
    },
    'access-walk-share-mongo': {
      group: 'access-walk',
      kind: 'measure',
      measure: 'walk',
      runs: walkShareRuns(HEAD_MONGO, BASE_MONGO),
      arms: armsOfRuns(walkShareRuns(HEAD_MONGO, BASE_MONGO)),
      answers: 'The walk share on MongoDB, as access-walk-share-pg.',
    },
    'access-walk-pg': {
      group: 'access-walk',
      kind: 'measure',
      measure: 'walk',
      runs: walkRuns(HEAD_PG, BASE_PG),
      arms: armsOfRuns(walkRuns(HEAD_PG, BASE_PG)),
      answers:
        "What the access walk costs live commands (X-77), on PostgreSQL: as access-walk-share-pg, the head's walk at its defaults against the baseline's, ABBA between two runs of the baseline with nothing to walk (main's A/A band). The head passes when each of those runs' p99 is within the band. Beside the verdict: the head's depositing into the accounts it stamps first, both builds' depositing into accounts not stamped (the wow.access subscription also stamps each at its first deposit), and the head's walk without deposits.",
    },
    'access-walk-mongo': {
      group: 'access-walk',
      kind: 'measure',
      measure: 'walk',
      runs: walkRuns(HEAD_MONGO, BASE_MONGO),
      arms: armsOfRuns(walkRuns(HEAD_MONGO, BASE_MONGO)),
      answers:
        'The access walk under live commands on MongoDB, as access-walk-pg.',
    },
    'access-dataset-ch-codecs': {
      group: 'codecs',
      kind: 'measure',
      measure: 'dataset-access',
      arms: [
        { ...ACCESS_DATASET_PG, id: 'lz4', args: ['--codecs=lz4'] },
        { ...ACCESS_DATASET_PG, id: 'codecs' },
      ],
      answers:
        "What the Sink's codecs cost a dataset's reads (CH-6, D421): access-dataset-ch's list page, count and aggregation under the dataset policy, its `_state` created without codecs (LZ4) against with the Sink's, two rounds ABBA on one runner.",
    },
    ...sinkSuites(HEAD_PG, BASE_PG),
    ...rawSuites(HEAD_PG, HEAD_MONGO),
    ...idleSuites(HEAD_PG, BASE_PG, HEAD_MONGO, BASE_MONGO),
  };
}
