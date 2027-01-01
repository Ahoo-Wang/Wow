---
name: b57-data-query-deprecated
tags: [behavior, deprecated-field]
runs: 3
max_turns: 10
allowed_tools: [Read, Glob, Grep, Skill]
---

Count dev orders whose state.oldStatus is SHIPPED. Give the code and the commands in your answer.

Files from the user's project, shown inline:

`order-deprecated-descriptor.json`:

```json
{
  "model" : "snapshot",
  "version" : "sha256:60dbbd94d5c57c529bd78f4a00df02a93fb73e8008d580f6a254b616575615ff",
  "timeZone" : "Z",
  "record" : {
    "identity" : "aggregateId",
    "paging" : [ "list", "paged", "cursor" ],
    "defaultScope" : "active",
    "rootOperators" : [ "id", "ids", "aggregate-id", "aggregate-ids", "tenant-id", "owner-id", "space-id", "deletion", "expression" ],
    "stream" : {
      "resumable" : true
    }
  },
  "limits" : {
    "maxListSize" : 1000,
    "defaultListSize" : 20,
    "maxPageSize" : 100,
    "maxPageWindow" : 10000,
    "maxFilterNodes" : 128,
    "maxFilterValues" : 1000,
    "maxSortFields" : 32,
    "aggregation" : {
      "maxGroups" : 32,
      "maxMetrics" : 64,
      "maxElements" : 5,
      "maxLimit" : 1000,
      "maxExpressionDepth" : 8,
      "maxExpressionNodes" : 256,
      "maxResidualGroups" : 10000
    }
  },
  "analysis" : {
    "metrics" : [ "count", "numeric", "any", "distinct-count", "percentile", "derived", "first", "last" ],
    "approximate" : [ "distinct-count", "percentile" ],
    "expressions" : true,
    "having" : {
      "metrics" : [ "count", "numeric", "distinct-count", "percentile", "derived" ]
    },
    "sort" : {
      "groups" : true,
      "metrics" : true
    },
    "dense" : true,
    "dateUnits" : [ "year", "quarter", "month", "week", "day", "hour", "minute", "second" ],
    "dateParts" : [ "day-of-week", "day-of-month", "hour-of-day", "month-of-year" ],
    "dateDiffUnits" : [ "second", "minute", "hour", "day" ],
    "firstLastOrderBy" : "lastEventTime",
    "windows" : [ "total", "running", "previous", "rank" ],
    "rootGroups" : true,
    "rounding" : [ {
      "arithmetic" : "double",
      "functions" : [ "sum", "avg", "min", "max", "stddev", "variance", "percentile" ],
      "fields" : [ "firstEventTime", "lastEventTime" ]
    }, {
      "arithmetic" : "double",
      "functions" : [ "sum", "avg", "stddev", "variance", "percentile" ],
      "fields" : [ "version" ]
    }, {
      "arithmetic" : "double",
      "functions" : [ "expression", "derived" ],
      "fields" : [ ]
    } ]
  },
  "fields" : [ {
    "path" : "access",
    "types" : [ "object" ],
    "kind" : "object",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "aggregateId",
    "role" : "aggregate-id",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "deleted",
    "role" : "deleted",
    "types" : [ "boolean" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "in", "not-in", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : false,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "firstEventTime",
    "role" : "first-event-time",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : false,
    "semantic" : {
      "type" : "temporal-epoch",
      "timeUnit" : "milliseconds"
    },
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "in", "not-in", "between", "is-null", "is-not-null", "exists", "not-exists", "today", "before-today", "tomorrow", "this-week", "next-week", "last-week", "this-month", "last-month", "recent-days", "earlier-days", "yesterday", "next-month", "last-year", "this-year", "next-year", "before-now", "after-now" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms", "histogram", "date-histogram", "date-part" ],
      "missingKey" : false,
      "functions" : [ "sum", "avg", "min", "max", "stddev", "variance" ],
      "distinctCount" : true,
      "percentile" : true,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : true,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "firstOperator",
    "types" : [ "object" ],
    "kind" : "object",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "firstOperator.actedElsewhere",
    "types" : [ "boolean" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "in", "not-in", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : false,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "firstOperator.id",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "firstOperator.tenantId",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "lastEventTime",
    "role" : "event-time",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : false,
    "semantic" : {
      "type" : "temporal-epoch",
      "timeUnit" : "milliseconds"
    },
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "in", "not-in", "between", "is-null", "is-not-null", "exists", "not-exists", "today", "before-today", "tomorrow", "this-week", "next-week", "last-week", "this-month", "last-month", "recent-days", "earlier-days", "yesterday", "next-month", "last-year", "this-year", "next-year", "before-now", "after-now" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms", "histogram", "date-histogram", "date-part" ],
      "missingKey" : false,
      "functions" : [ "sum", "avg", "min", "max", "stddev", "variance" ],
      "distinctCount" : true,
      "percentile" : true,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : true,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "operator",
    "types" : [ "object" ],
    "kind" : "object",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "operator.actedElsewhere",
    "types" : [ "boolean" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "in", "not-in", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : false,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "operator.id",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "operator.tenantId",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "ownerId",
    "role" : "owner-id",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "schedules",
    "types" : [ "object" ],
    "kind" : "object",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "spaceId",
    "role" : "space-id",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "state",
    "types" : [ "object" ],
    "kind" : "object",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.oldStatus",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "deprecated" : {
      "message" : "Use state.status."
    },
    "aliases" : [ ]
  }, {
    "path" : "state.status",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "tenantId",
    "role" : "tenant-id",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms" ],
      "missingKey" : true,
      "functions" : [ ],
      "distinctCount" : true,
      "percentile" : false,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : false,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  }, {
    "path" : "version",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : false,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "in", "not-in", "between", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    },
    "aggregate" : {
      "groups" : [ "terms", "histogram" ],
      "missingKey" : false,
      "functions" : [ "sum", "avg", "min", "max", "stddev", "variance" ],
      "distinctCount" : true,
      "percentile" : true,
      "any" : true,
      "firstLast" : true,
      "expressionInput" : true,
      "inMetricFilter" : true
    },
    "aliases" : [ ]
  } ],
  "elements" : [ ],
  "dynamic" : [ {
    "pattern" : "schedules.{key}",
    "types" : [ "object" ],
    "kind" : "object",
    "nullable" : false,
    "filter" : {
      "operators" : [ "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    }
  }, {
    "pattern" : "schedules.{key}.epochMillis",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : false,
    "semantic" : {
      "type" : "temporal-epoch",
      "timeUnit" : "milliseconds"
    },
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "in", "not-in", "between", "is-null", "is-not-null", "exists", "not-exists", "today", "before-today", "tomorrow", "this-week", "next-week", "last-week", "this-month", "last-month", "recent-days", "earlier-days", "yesterday", "next-month", "last-year", "this-year", "next-year", "before-now", "after-now" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    }
  }, {
    "pattern" : "schedules.{key}.expression",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    }
  }, {
    "pattern" : "schedules.{key}.millis",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : false,
    "semantic" : {
      "type" : "duration",
      "timeUnit" : "milliseconds"
    },
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "in", "not-in", "between", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    }
  }, {
    "pattern" : "schedules.{key}.misfire",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    }
  }, {
    "pattern" : "schedules.{key}.timeZone",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    }
  }, {
    "pattern" : "schedules.{key}.type",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : true,
      "cursor" : true
    }
  } ],
  "constraints" : [ {
    "type" : "null-or-empty-as-missing",
    "fields" : [ "firstOperator", "operator", "ownerId", "spaceId", "state.oldStatus" ]
  }, {
    "type" : "array-equality"
  }, {
    "type" : "computed-overflow-omitted"
  }, {
    "type" : "cursor-unique-sort",
    "appended" : "aggregateId",
    "fields" : [ "tenantId", "aggregateId" ]
  } ]
}
```
