---
name: b68-view-definition-drift
tags: [behavior, drift, revision]
runs: 3
max_turns: 10
allowed_tools: [Read, Glob, Grep, Skill]
---

服务升级后订单快照的能力描述变成了这一版（旧版已作为 order-snapshot-descriptor.json 提交在定义旁边），请修订订单视图定义与系统视图。在回答里给出代码和命令。

Files from the user's project, shown inline:

`order-snapshot-descriptor.json` (the committed old version):

```json
{
  "model" : "snapshot",
  "version" : "sha256:8b125d7d239bd16bdb86f164a05b6eb5248c83b676b2c8dab3ae095d8759b15f",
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
      "fields" : [ "firstEventTime", "lastEventTime", "state.createdAt", "state.paidAmount", "state.paidAt" ]
    }, {
      "arithmetic" : "double",
      "functions" : [ "sum", "avg", "stddev", "variance", "percentile" ],
      "fields" : [ "state.items.qty", "version" ]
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
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer",
    "types" : [ "object" ],
    "kind" : "object",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer.annualIncome",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "sensitivity" : {
      "level" : "confidential",
      "comparable" : false,
      "aggregationFilterable" : false,
      "aggregatable" : false,
      "mask" : "full"
    },
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer.idCard",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "sensitivity" : {
      "level" : "confidential",
      "comparable" : false,
      "aggregationFilterable" : false,
      "aggregatable" : false,
      "mask" : "full"
    },
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer.level",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "enum" : [ {
      "value" : "REGULAR"
    }, {
      "value" : "SILVER"
    }, {
      "value" : "GOLD"
    } ],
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
    "path" : "state.buyer.nick",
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
    "path" : "state.buyer.phone",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "sensitivity" : {
      "level" : "display",
      "comparable" : false,
      "aggregationFilterable" : false,
      "aggregatable" : false,
      "mask" : "full"
    },
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.channel",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "enum" : [ {
      "value" : "APP"
    }, {
      "value" : "MINI_PROGRAM"
    }, {
      "value" : "WEB"
    } ],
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
    "path" : "state.createdAt",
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
    "path" : "state.items",
    "types" : [ "object" ],
    "kind" : "array",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.items.qty",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "in", "not-in", "between", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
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
    "scope" : "state.items",
    "aliases" : [ ]
  }, {
    "path" : "state.items.sku",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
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
    "scope" : "state.items",
    "aliases" : [ ]
  }, {
    "path" : "state.items.title",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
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
    "scope" : "state.items",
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
    "path" : "state.orderNo",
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
    "path" : "state.paidAmount",
    "types" : [ "decimal" ],
    "kind" : "scalar",
    "nullable" : true,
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
  }, {
    "path" : "state.paidAt",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : true,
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
    "path" : "state.remark",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "description" : "Free text the buyer wrote; stored unindexed.",
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.status",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "enum" : [ {
      "value" : "PENDING_PAYMENT"
    }, {
      "value" : "PAID"
    }, {
      "value" : "SHIPPED"
    }, {
      "value" : "SIGNED"
    }, {
      "value" : "CANCELLED"
    } ],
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
    "path" : "state.warehouse",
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
  "elements" : [ {
    "path" : "state.items",
    "filter" : true,
    "aggregate" : true
  } ],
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
    "fields" : [ "firstOperator", "operator", "ownerId", "spaceId", "state.buyer.level", "state.buyer.nick", "state.channel", "state.items.qty", "state.items.sku", "state.items.title", "state.oldStatus", "state.paidAmount", "state.paidAt", "state.warehouse" ]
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

`order-snapshot-descriptor-v2.json` (the new version from the upgraded service):

```json
{
  "model" : "snapshot",
  "version" : "sha256:441e6ec37528e8bf52ca8053528bd71be2538df3622466fbbd0f5e0fcd7811c9",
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
      "fields" : [ "firstEventTime", "lastEventTime", "state.createdAt", "state.paidAmount", "state.paidAt" ]
    }, {
      "arithmetic" : "double",
      "functions" : [ "sum", "avg", "stddev", "variance", "percentile" ],
      "fields" : [ "state.items.qty", "version" ]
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
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer",
    "types" : [ "object" ],
    "kind" : "object",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer.annualIncome",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "sensitivity" : {
      "level" : "confidential",
      "comparable" : false,
      "aggregationFilterable" : false,
      "aggregatable" : false,
      "mask" : "full"
    },
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer.idCard",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "sensitivity" : {
      "level" : "confidential",
      "comparable" : false,
      "aggregationFilterable" : false,
      "aggregatable" : false,
      "mask" : "full"
    },
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer.level",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "enum" : [ {
      "value" : "REGULAR"
    }, {
      "value" : "SILVER"
    }, {
      "value" : "GOLD"
    } ],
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
      "message" : "Use state.buyer.tier."
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer.nick",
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
    "path" : "state.buyer.phone",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "sensitivity" : {
      "level" : "display",
      "comparable" : false,
      "aggregationFilterable" : false,
      "aggregatable" : false,
      "mask" : "full"
    },
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.buyer.tier",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "enum" : [ {
      "value" : "T1"
    }, {
      "value" : "T2"
    }, {
      "value" : "T3"
    }, {
      "value" : "T4"
    } ],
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
    "path" : "state.channel",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "enum" : [ {
      "value" : "APP"
    }, {
      "value" : "MINI_PROGRAM"
    }, {
      "value" : "WEB"
    } ],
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
    "path" : "state.createdAt",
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
    "path" : "state.items",
    "types" : [ "object" ],
    "kind" : "array",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
    },
    "aliases" : [ ]
  }, {
    "path" : "state.items.qty",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "in", "not-in", "between", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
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
    "scope" : "state.items",
    "aliases" : [ ]
  }, {
    "path" : "state.items.sku",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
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
    "scope" : "state.items",
    "aliases" : [ ]
  }, {
    "path" : "state.items.title",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "project" : true,
    "filter" : {
      "operators" : [ "eq", "ne", "gt", "gte", "lt", "lte", "contains", "starts-with", "ends-with", "in", "not-in", "between", "is-empty-string", "is-not-empty-string", "is-null", "is-not-null", "exists", "not-exists" ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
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
    "scope" : "state.items",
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
    "path" : "state.orderNo",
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
    "path" : "state.paidAmount",
    "types" : [ "decimal" ],
    "kind" : "scalar",
    "nullable" : true,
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
  }, {
    "path" : "state.paidAt",
    "types" : [ "integer" ],
    "kind" : "scalar",
    "nullable" : true,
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
    "path" : "state.status",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : false,
    "enum" : [ {
      "value" : "PENDING_PAYMENT"
    }, {
      "value" : "PAID"
    }, {
      "value" : "SHIPPED"
    }, {
      "value" : "SIGNED"
    }, {
      "value" : "CANCELLED"
    } ],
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
    "path" : "state.warehouse",
    "types" : [ "string" ],
    "kind" : "scalar",
    "nullable" : true,
    "sensitivity" : {
      "level" : "display",
      "comparable" : false,
      "aggregationFilterable" : false,
      "aggregatable" : false,
      "mask" : "full"
    },
    "project" : true,
    "filter" : {
      "operators" : [ ]
    },
    "sort" : {
      "paged" : false,
      "cursor" : false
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
  "elements" : [ {
    "path" : "state.items",
    "filter" : true,
    "aggregate" : true
  } ],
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
    "fields" : [ "firstOperator", "operator", "ownerId", "spaceId", "state.buyer.level", "state.buyer.nick", "state.buyer.tier", "state.channel", "state.items.qty", "state.items.sku", "state.items.title", "state.oldStatus", "state.paidAmount", "state.paidAt" ]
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
