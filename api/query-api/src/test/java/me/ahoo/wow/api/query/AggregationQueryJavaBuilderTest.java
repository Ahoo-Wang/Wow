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

package me.ahoo.wow.api.query;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AggregationQueryJavaBuilderTest {
    private static final long PAST_SAFE_INT = 9_007_199_254_740_993L;

    @Test
    void shouldBuildFullAggregationQueryFluentlyFromJava() {
        QueryField<Object> statusField = QueryField.of("state.status");
        QueryField<Object> amountField = QueryField.of("amount");
        QueryField<Object> customerField = QueryField.of("customerId");
        QueryField<Object> createdField = QueryField.of("createdAt");
        QueryField<Object> paidAtField = QueryField.of("paidAt");
        QueryField<Object> shippedAtField = QueryField.of("shippedAt");
        QueryField<Object> versionField = QueryField.of("version");
        FilterExpression paid = EqualFilter.of(statusField, "PAID");
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");

        AggregationExpression lineTotal = AggregationExpression.field("price")
            .multiply(AggregationExpression.field("quantity"))
            .subtract(AggregationExpression.constant(5.0))
            .add(AggregationExpression.field(amountField))
            .divide(AggregationExpression.constant(2.0));
        AggregationExpression leadHours = AggregationExpression.dateDiff("paidAt", "shippedAt", DateDiffUnit.HOUR);
        AggregationExpression leadDays = AggregationExpression.dateDiff(paidAtField, shippedAtField, DateDiffUnit.DAY);

        AggregationQuery query = AggregationQuery.builder()
            .filter(paid)
            .expand("state.orders")
            .expand("lines", GreaterThanFilter.of(QueryField.of("quantity"), 0))
            .expand(QueryField.of("discounts"))
            .expand(QueryField.of("taxes"), GreaterThanFilter.of(QueryField.of("rate"), 0))
            .terms("region", "region")
            .terms("channel", "channel", "UNKNOWN")
            .terms(statusField, "status", "NONE", AggregationGroupScope.ELEMENT)
            .terms(lineTotal, "band")
            .terms(leadHours, "leadBand", AggregationGroupScope.ELEMENT)
            .histogram("amount", 50.0, "amountBucket")
            .histogram(amountField, 100.0, "amountBucketField", AggregationGroupScope.ELEMENT)
            .histogram(lineTotal, 25.0, "lineBucket")
            .dateHistogram("createdAt", AggregationDateUnit.DAY, "day", shanghai)
            .dateHistogram(createdField, AggregationDateUnit.MONTH, "month", shanghai, false, AggregationGroupScope.ELEMENT)
            .datePart("createdAt", AggregationDatePart.HOUR_OF_DAY, "hour", shanghai)
            .datePart(createdField, AggregationDatePart.DAY_OF_WEEK, "weekday", shanghai, false, AggregationGroupScope.ELEMENT)
            .count("orders")
            .count("paidOrders", paid)
            .any("productName", "sampleName")
            .any(QueryField.of("productName"), "paidSampleName", paid)
            .first("status", "firstStatus")
            .first("status", "firstPaidStatus", "version", paid)
            .first(statusField, "firstFieldStatus", versionField)
            .first(statusField, "firstFieldPaidStatus", versionField, paid)
            .last("status", "lastStatus")
            .last("status", "lastPaidStatus", "version", paid)
            .last(statusField, "lastFieldStatus", versionField)
            .last(statusField, "lastFieldPaidStatus", versionField, paid)
            .sum("amount", "gmv")
            .sum(amountField, "gmvField", paid)
            .sum(lineTotal, "gmvExpr")
            .avg("amount", "avgAmount")
            .avg(amountField, "avgField", paid)
            .avg(leadHours, "avgLead")
            .min("amount", "minAmount")
            .min(amountField, "minField", paid)
            .min(leadDays, "minLeadDays")
            .max("amount", "maxAmount")
            .max(amountField, "maxField", paid)
            .max(leadDays, "maxLeadDays")
            .distinctCount("customerId", "customers")
            .distinctCount(customerField, "paidCustomers", paid)
            .distinctCount(lineTotal, "distinctLines")
            .stddev("amount", "amtStddev")
            .stddev(amountField, "amtStddevPaid", paid)
            .stddev(lineTotal, "lineStddev")
            .variance("amount", "amtVariance")
            .variance(amountField, "amtVariancePaid", paid)
            .variance(lineTotal, "lineVariance")
            .percentile("amount", 95.0, "amtP95")
            .percentile(amountField, 99.0, "amtP99Paid", paid)
            .percentile(lineTotal, 90.0, "lineP90")
            .median("amount", "amtMedian")
            .median(amountField, "amtMedianPaid", paid)
            .median(lineTotal, "lineMedian")
            .derived("aov", DerivedExpression.ref("gmv").divide(DerivedExpression.ref("orders")))
            .derived("adjusted", DerivedExpression.ref("gmv").add(DerivedExpression.constant(10.0))
                .subtract(DerivedExpression.constant(2.0)).multiply(DerivedExpression.constant(1.5)))
            .derived("share", DerivedExpression.ref("gmv").divide(DerivedExpression.total("gmv", "region")))
            .derived("cumGmv", DerivedExpression.running("gmv", Sort.of(QueryField.of("day"), Sort.Direction.ASC)))
            .derived("maGmv", DerivedExpression.running(
                "gmv", Sort.of(QueryField.of("day"), Sort.Direction.ASC), List.of("region"), 3, RunningFunction.AVG))
            .derived("prevGmv", DerivedExpression.previous("gmv", "day", 1, AggregationDateUnit.YEAR))
            .derived("rankGmv", DerivedExpression.rank("gmv", List.of("region"), Sort.Direction.DESC))
            .having(HavingExpression.gt("orders", 10L)
                .and(HavingExpression.gte("gmv", new BigDecimal("1000.00")))
                .or(HavingExpression.isNotNull("avgAmount")))
            .sortDesc("gmv")
            .sortAsc("day")
            .sort(Sort.of(QueryField.of("region"), Sort.Direction.ASC))
            .limit(50)
            .build();

        assertEquals(paid, query.getFilter());
        assertEquals(4, query.getElements().size());
        assertEquals(12, query.getGroupBy().size());
        assertEquals(46, query.getMetrics().size());
        assertEquals(3, query.getSort().size());
        assertEquals(50, query.getLimit());
        assertEquals(
            HavingExpression.Or.of(List.of(
                HavingExpression.And.of(List.of(
                    HavingExpression.Condition.of("orders", ComparisonOperator.GT, 10L),
                    HavingExpression.Condition.of("gmv", ComparisonOperator.GTE, new BigDecimal("1000.00"))
                )),
                HavingExpression.IsNull.of("avgAmount", true)
            )),
            query.getHaving()
        );

        // toBuilder preserves every field and allows overriding individual parts.
        AggregationQuery tweaked = query.toBuilder()
            .limit(20)
            .having(null)
            .build();
        assertEquals(20, tweaked.getLimit());
        assertNull(tweaked.getHaving());
        assertEquals(query.getMetrics(), tweaked.getMetrics());
        assertEquals(query.getGroupBy(), tweaked.getGroupBy());
        assertNull(AggregationQuery.builder().count("orders").build().getLimit());
    }

    @Test
    void builderShouldSupportCollectionSettersAndSingleItemAppenders() {
        AggregationElement element = AggregationElement.of(QueryField.of("state.items"));
        AggregationGroup group = AggregationGroup.Terms.of(QueryField.of("sku"), "sku");
        AggregationMetric metric = AggregationMetric.Count.of("count");
        Sort sort = Sort.of(QueryField.of("count"), Sort.Direction.DESC);

        AggregationQuery built = AggregationQuery.builder()
            .elements(List.of(element))
            .groupBy(List.of(group))
            .metrics(List.of(metric))
            .sort(List.of(sort))
            .build();

        AggregationQuery appended = AggregationQuery.builder()
            .element(element)
            .group(group)
            .metric(metric)
            .sort(sort)
            .build();

        assertEquals(built, appended);
    }

    @Test
    void builderShouldSupportDefaultOverloadsForQueryFieldsAndWindows() {
        QueryField<Object> statusField = QueryField.of("status");
        QueryField<Object> amountField = QueryField.of("amount");
        QueryField<Object> customerField = QueryField.of("customerId");
        QueryField<Object> createdField = QueryField.of("createdAt");

        AggregationQuery query = AggregationQuery.builder()
            .terms(statusField, "status")
            .histogram(amountField, 10.0, "amountBucket")
            .dateHistogram("createdAt", AggregationDateUnit.DAY, "day")
            .dateHistogram(createdField, AggregationDateUnit.MONTH, "month")
            .datePart("createdAt", AggregationDatePart.HOUR_OF_DAY, "hour")
            .datePart(createdField, AggregationDatePart.DAY_OF_WEEK, "weekday")
            .any(statusField, "anyStatus")
            .first(statusField, "firstStatus")
            .last(statusField, "lastStatus")
            .sum(amountField, "sumAmount")
            .avg(amountField, "avgAmount")
            .min(amountField, "minAmount")
            .max(amountField, "maxAmount")
            .distinctCount(customerField, "customers")
            .stddev(amountField, "stddevAmount")
            .variance(amountField, "varianceAmount")
            .percentile(amountField, 95.0, "p95Amount")
            .median(amountField, "medianAmount")
            .derived("prevDay", DerivedExpression.previous("sumAmount", "day"))
            .derived("rankDefault", DerivedExpression.rank("sumAmount"))
            .build();

        assertEquals(6, query.getGroupBy().size());
        assertEquals(14, query.getMetrics().size());
        AggregationGroup.DateHistogram dayGroup = (AggregationGroup.DateHistogram) query.getGroupBy().get(2);
        assertNull(dayGroup.getTimeZone());
        assertEquals("UTC", dayGroup.effectiveTimeZone());
        AggregationMetric.Derived prev = (AggregationMetric.Derived) query.getMetrics().get(12);
        assertEquals(DerivedExpression.Previous.of("sumAmount", "day"), prev.getExpression());
        AggregationMetric.Derived rank = (AggregationMetric.Derived) query.getMetrics().get(13);
        assertEquals(DerivedExpression.Rank.of("sumAmount"), rank.getExpression());
    }

    @Test
    void termsAndHistogramFactoriesShouldTakeFieldOrExpressionWithoutNullPlaceholders() {
        QueryField<Object> status = QueryField.of("state.status");
        AggregationExpression expr = AggregationExpression.field("price").multiply(AggregationExpression.field("qty"));

        AggregationGroup.Terms fieldTerms = AggregationGroup.Terms.of(status, "status");
        AggregationGroup.Terms fieldTermsWithMissing = AggregationGroup.Terms.of(status, "status", "UNKNOWN");
        AggregationGroup.Terms fieldTermsWithScope =
            AggregationGroup.Terms.of(status, "status", "UNKNOWN", AggregationGroupScope.ROOT);
        AggregationGroup.Terms exprTerms = AggregationGroup.Terms.of(expr, "band");
        AggregationGroup.Terms exprTermsWithScope =
            AggregationGroup.Terms.of(expr, "band", AggregationGroupScope.ELEMENT);

        assertEquals(status, fieldTerms.getField());
        assertEquals("UNKNOWN", fieldTermsWithMissing.getMissingKey());
        assertEquals(AggregationGroupScope.ROOT, fieldTermsWithScope.getScope());
        assertEquals(expr, exprTerms.getExpression());
        assertNull(exprTerms.getField());
        assertEquals(AggregationGroupScope.ELEMENT, exprTermsWithScope.getScope());

        AggregationGroup.Histogram fieldHist = AggregationGroup.Histogram.of(QueryField.of("amount"), "bucket", 10.0);
        AggregationGroup.Histogram fieldHistScope =
            AggregationGroup.Histogram.of(QueryField.of("amount"), "bucket", 10.0, AggregationGroupScope.ROOT);
        AggregationGroup.Histogram exprHist = AggregationGroup.Histogram.of(expr, "exprBucket", 50.0);
        AggregationGroup.Histogram exprHistScope =
            AggregationGroup.Histogram.of(expr, "exprBucket", 50.0, AggregationGroupScope.ELEMENT);

        assertEquals(10.0, fieldHist.getInterval());
        assertEquals(AggregationGroupScope.ROOT, fieldHistScope.getScope());
        assertEquals(expr, exprHist.getExpression());
        assertEquals(AggregationGroupScope.ELEMENT, exprHistScope.getScope());

        // The old always-failing Terms.of(String) and Histogram.of(String, double) overloads are gone.
        boolean hasBrokenTermsOf = Arrays.stream(AggregationGroup.Terms.class.getMethods())
            .anyMatch(m -> m.getName().equals("of")
                && m.getParameterCount() == 1
                && m.getParameterTypes()[0].equals(String.class));
        assertFalse(hasBrokenTermsOf);

        boolean hasBrokenHistogramOf = Arrays.stream(AggregationGroup.Histogram.class.getMethods())
            .anyMatch(m -> m.getName().equals("of")
                && m.getParameterCount() == 2
                && m.getParameterTypes()[0].equals(String.class));
        assertFalse(hasBrokenHistogramOf);
    }

    @Test
    void havingFactoriesShouldSupportExactLongDoubleAndBigDecimal() {
        HavingExpression.Condition exactLong = HavingExpression.eq("c", PAST_SAFE_INT);
        assertEquals(BigDecimal.valueOf(PAST_SAFE_INT), exactLong.getValue());
        assertEquals(ComparisonOperator.EQ, exactLong.getOperator());
        assertEquals(BigDecimal.valueOf(1.5), HavingExpression.eq("c", 1.5).getValue());
        assertEquals(BigDecimal.TEN, HavingExpression.eq("c", BigDecimal.TEN).getValue());

        assertEquals(ComparisonOperator.NE, HavingExpression.ne("c", 2L).getOperator());
        assertEquals(BigDecimal.valueOf(2.5), HavingExpression.ne("c", 2.5).getValue());
        assertEquals(BigDecimal.ONE, HavingExpression.ne("c", BigDecimal.ONE).getValue());

        assertEquals(ComparisonOperator.GT, HavingExpression.gt("c", 2.5).getOperator());
        assertEquals(BigDecimal.valueOf(3L), HavingExpression.gt("c", 3L).getValue());
        assertEquals(BigDecimal.TEN, HavingExpression.gt("c", BigDecimal.TEN).getValue());

        assertEquals(ComparisonOperator.GTE, HavingExpression.gte("c", BigDecimal.TEN).getOperator());
        assertEquals(BigDecimal.valueOf(4.5), HavingExpression.gte("c", 4.5).getValue());
        assertEquals(BigDecimal.valueOf(4L), HavingExpression.gte("c", 4L).getValue());

        assertEquals(ComparisonOperator.LT, HavingExpression.lt("c", 5L).getOperator());
        assertEquals(BigDecimal.valueOf(5.5), HavingExpression.lt("c", 5.5).getValue());
        assertEquals(BigDecimal.ONE, HavingExpression.lt("c", BigDecimal.ONE).getValue());

        assertEquals(ComparisonOperator.LTE, HavingExpression.lte("c", 5.5).getOperator());
        assertEquals(BigDecimal.valueOf(6L), HavingExpression.lte("c", 6L).getValue());
        assertEquals(BigDecimal.TEN, HavingExpression.lte("c", BigDecimal.TEN).getValue());

        HavingExpression.Between betweenLong = HavingExpression.between("c", 1L, PAST_SAFE_INT);
        assertEquals(BigDecimal.valueOf(PAST_SAFE_INT), betweenLong.getUpper());
        assertEquals(BigDecimal.valueOf(1.5), HavingExpression.between("c", 1.5, 2.5).getLower());
        assertEquals(BigDecimal.TEN, HavingExpression.between("c", BigDecimal.ONE, BigDecimal.TEN).getUpper());

        HavingExpression.In inLongs = HavingExpression.isIn("c", 1L, PAST_SAFE_INT);
        assertEquals(List.of(BigDecimal.ONE, BigDecimal.valueOf(PAST_SAFE_INT)), inLongs.getValues());
        assertEquals(2, HavingExpression.isIn("c", 1.5, 2.5).getValues().size());
        assertEquals(2, HavingExpression.isIn("c", BigDecimal.ONE, BigDecimal.TEN).getValues().size());

        assertFalse(HavingExpression.isNull("c").getNegated());
        assertTrue(HavingExpression.isNotNull("c").getNegated());

        HavingExpression combined = HavingExpression.and(
            HavingExpression.gt("c", 0L),
            HavingExpression.or(HavingExpression.eq("c", 1L), HavingExpression.eq("c", 2L))
        );
        assertEquals(2, ((HavingExpression.And) combined).getOperands().size());

        assertThrows(IllegalArgumentException.class, () -> HavingExpression.gt("c", Double.NaN));
    }
}
