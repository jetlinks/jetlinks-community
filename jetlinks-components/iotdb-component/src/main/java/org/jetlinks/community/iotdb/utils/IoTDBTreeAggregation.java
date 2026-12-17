/*
 * Copyright 2025 JetLinks https://www.jetlinks.cn
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jetlinks.community.iotdb.utils;

import org.hswebframework.ezorm.core.param.Term;
import org.jetlinks.community.Interval;
import org.jetlinks.community.timeseries.query.Aggregation;
import org.jetlinks.reactor.ql.utils.CastUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Function;

/**
 * Builds Tree model aggregation SQL over many devices, such as all things of a metric.
 * <p>
 * Without value filters, {@code GROUP BY LEVEL} merges the devices inside IoTDB. A WHERE clause on a
 * measurement is evaluated over every matched series together in that form, so with value filters each
 * device is aggregated separately ({@code ALIGN BY DEVICE}) and the partial results are merged here.
 */
public final class IoTDBTreeAggregation {

    public static final String TIME = "time";

    private final List<Aggregation> aggregations;
    private final List<String> columns;

    private IoTDBTreeAggregation(List<Aggregation> aggregations, List<String> columns) {
        this.aggregations = aggregations;
        this.columns = columns;
    }

    /**
     * @param aggregations aggregation functions, one per column
     * @param columns      measurement names
     */
    public static IoTDBTreeAggregation of(List<Aggregation> aggregations, List<String> columns) {
        if (aggregations.size() != columns.size() || aggregations.isEmpty()) {
            throw new IllegalArgumentException("Each IoTDB aggregation needs exactly one column");
        }
        for (Aggregation aggregation : aggregations) {
            if (aggregation == null) {
                throw new IllegalArgumentException("Aggregation function is required");
            }
            switch (aggregation) {
                case COUNT:
                case SUM:
                case AVG:
                case MAX:
                case MIN:
                    break;
                default:
                    throw new UnsupportedOperationException("IoTDB Tree model does not support aggregation: " + aggregation);
            }
        }
        return new IoTDBTreeAggregation(List.copyOf(aggregations), List.copyOf(columns));
    }

    /**
     * Whether the terms filter on anything other than time, which requires per-device aggregation.
     */
    public static boolean hasValueFilter(List<Term> terms) {
        if (terms == null) {
            return false;
        }
        for (Term term : terms) {
            if (term == null) {
                continue;
            }
            if (term.getColumn() != null && !isTimeColumn(term.getColumn())) {
                return true;
            }
            if (hasValueFilter(term.getTerms())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Runs the aggregation and returns one row per bucket, newest first. Each row holds {@link #TIME}
     * (when grouped by time) and the results as {@code agg_0}, {@code agg_1}, ... in the order of the columns.
     *
     * @param from      FROM clause, one or more path patterns
     * @param where     WHERE clause including the leading space, or an empty string
     * @param level     path level that identifies the metric, e.g. 2 for root.database.metric
     * @param interval  time bucket size, or null for a single bucket
     * @param start     inclusive start of the first bucket, aligned to the interval
     * @param end       exclusive end of the last bucket
     * @param perDevice aggregate each device and merge the results, required when {@code where} filters values
     * @param query     executes SQL and returns rows with unquoted column names
     */
    public Flux<Map<String, Object>> execute(String from,
                                             String where,
                                             int level,
                                             Interval interval,
                                             long start,
                                             long end,
                                             boolean perDevice,
                                             Function<String, Flux<Map<String, Object>>> query) {
        String groupByTime = interval == null
            ? ""
            : "([" + start + ", " + end + "), " + IoTDBSqlUtils.duration(interval) + ")";
        if (!perDevice) {
            StringJoiner select = new StringJoiner(", ");
            for (int i = 0; i < columns.size(); i++) {
                select.add(function(aggregations.get(i)) + "(" + IoTDBSqlUtils.quoteTreeNode(columns.get(i)) + ") AS " + alias(i));
            }
            String sql = "SELECT " + select + " FROM " + from + where
                + " GROUP BY " + (groupByTime.isEmpty() ? "" : groupByTime + ", ") + "LEVEL = " + level
                + (groupByTime.isEmpty() ? "" : " ORDER BY TIME DESC");
            return query.apply(sql).filter(this::hasValue);
        }
        StringJoiner select = new StringJoiner(", ");
        for (int i = 0; i < columns.size(); i++) {
            String column = IoTDBSqlUtils.quoteTreeNode(columns.get(i));
            Aggregation aggregation = aggregations.get(i);
            if (aggregation == Aggregation.AVG || aggregation == Aggregation.SUM) {
                select.add("SUM(" + column + ") AS sum_" + i);
            }
            if (aggregation == Aggregation.AVG || aggregation == Aggregation.COUNT) {
                select.add("COUNT(" + column + ") AS count_" + i);
            }
            if (aggregation == Aggregation.MAX || aggregation == Aggregation.MIN) {
                select.add(function(aggregation) + "(" + column + ") AS " + alias(i));
            }
        }
        String sql = "SELECT " + select + " FROM " + from + where
            + (groupByTime.isEmpty() ? "" : " GROUP BY " + groupByTime) + " ALIGN BY DEVICE";
        return query
            .apply(sql)
            .collect(LinkedHashMap<Long, Partial>::new, (buckets, row) -> {
                Object time = row.get(TIME);
                long bucket = time == null ? 0L : CastUtils.castNumber(time).longValue();
                buckets.computeIfAbsent(bucket, ignore -> new Partial(aggregations)).add(row);
            })
            .flatMapIterable(buckets -> {
                List<Map.Entry<Long, Partial>> entries = new ArrayList<>(buckets.entrySet());
                entries.sort(Map.Entry.<Long, Partial>comparingByKey(Comparator.reverseOrder()));
                List<Map<String, Object>> rows = new ArrayList<>(entries.size());
                for (Map.Entry<Long, Partial> entry : entries) {
                    Map<String, Object> row = entry.getValue().result();
                    if (interval != null) {
                        row.put(TIME, entry.getKey());
                    }
                    if (hasValue(row)) {
                        rows.add(row);
                    }
                }
                return rows;
            });
    }

    public static String alias(int index) {
        return "agg_" + index;
    }

    // Empty buckets come back with null values and a zero count.
    private boolean hasValue(Map<String, Object> row) {
        for (int i = 0; i < aggregations.size(); i++) {
            Object value = row.get(alias(i));
            if (value == null) {
                continue;
            }
            if (aggregations.get(i) != Aggregation.COUNT || CastUtils.castNumber(value).longValue() != 0) {
                return true;
            }
        }
        return false;
    }

    private static String function(Aggregation aggregation) {
        switch (aggregation) {
            case COUNT:
                return "COUNT";
            case SUM:
                return "SUM";
            case AVG:
                return "AVG";
            case MAX:
                return "MAX_VALUE";
            case MIN:
                return "MIN_VALUE";
            default:
                throw new UnsupportedOperationException("IoTDB Tree model does not support aggregation: " + aggregation);
        }
    }

    private static boolean isTimeColumn(String column) {
        return "time".equalsIgnoreCase(column)
            || "timestamp".equalsIgnoreCase(column)
            || "_ts".equalsIgnoreCase(column);
    }

    private static final class Partial {
        private final List<Aggregation> aggregations;
        private final long[] counts;
        private final Double[] sums;
        private final Double[] extremes;

        private Partial(List<Aggregation> aggregations) {
            this.aggregations = aggregations;
            this.counts = new long[aggregations.size()];
            this.sums = new Double[aggregations.size()];
            this.extremes = new Double[aggregations.size()];
        }

        private void add(Map<String, Object> row) {
            for (int i = 0; i < aggregations.size(); i++) {
                Object count = row.get("count_" + i);
                if (count != null) {
                    counts[i] += CastUtils.castNumber(count).longValue();
                }
                Object sum = row.get("sum_" + i);
                if (sum != null) {
                    sums[i] = (sums[i] == null ? 0d : sums[i]) + CastUtils.castNumber(sum).doubleValue();
                }
                Object extreme = row.get(alias(i));
                if (extreme != null) {
                    double value = CastUtils.castNumber(extreme).doubleValue();
                    if (extremes[i] == null) {
                        extremes[i] = value;
                    } else if (aggregations.get(i) == Aggregation.MAX) {
                        extremes[i] = Math.max(extremes[i], value);
                    } else {
                        extremes[i] = Math.min(extremes[i], value);
                    }
                }
            }
        }

        private Map<String, Object> result() {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < aggregations.size(); i++) {
                Object value;
                switch (aggregations.get(i)) {
                    case COUNT:
                        value = counts[i];
                        break;
                    case SUM:
                        value = sums[i];
                        break;
                    case AVG:
                        value = counts[i] == 0 || sums[i] == null ? null : sums[i] / counts[i];
                        break;
                    default:
                        value = extremes[i];
                }
                row.put(alias(i), value);
            }
            return row;
        }
    }
}
