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
package org.jetlinks.community.iotdb.timeseries;

import org.hswebframework.ezorm.core.param.QueryParam;
import org.hswebframework.ezorm.core.param.Sort;
import org.hswebframework.ezorm.core.param.Term;
import org.hswebframework.web.api.crud.entity.PagerResult;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;
import org.hswebframework.web.id.IDGenerator;
import org.jetlinks.community.Interval;
import org.jetlinks.community.iotdb.IoTDBRowSequencer;
import org.jetlinks.community.iotdb.IoTDBTreeOperations;
import org.jetlinks.community.iotdb.IoTDBTreeRecord;
import org.jetlinks.community.iotdb.utils.IoTDBSqlUtils;
import org.jetlinks.community.iotdb.utils.IoTDBTreeAggregation;
import org.jetlinks.community.things.data.ThingsDataConstants;
import org.jetlinks.community.timeseries.TimeSeriesData;
import org.jetlinks.community.timeseries.TimeSeriesService;
import org.jetlinks.community.timeseries.query.Aggregation;
import org.jetlinks.community.timeseries.query.AggregationColumn;
import org.jetlinks.community.timeseries.query.AggregationData;
import org.jetlinks.community.timeseries.query.AggregationQueryParam;
import org.jetlinks.community.timeseries.query.Group;
import org.jetlinks.community.timeseries.query.TimeGroup;
import org.jetlinks.reactor.ql.utils.CastUtils;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Tree model time series: rows of a metric are stored as aligned devices {@code root.{database}.{metric}.{seq}},
 * where {@code seq} is the {@link IoTDBRowSequencer row sequence} that keeps rows of the same millisecond apart.
 */
public class IoTDBTreeTimeSeriesService implements TimeSeriesService {

    // root(0).database(1).metric(2): aggregations merge every sequence device of the metric.
    private static final int METRIC_LEVEL = 2;

    private final String metricPath;
    private final String devices;
    private final IoTDBTreeOperations operations;
    private final IoTDBRowSequencer sequencer = new IoTDBRowSequencer();
    private final Supplier<Map<String, String>> types;

    public IoTDBTreeTimeSeriesService(String metric,
                                      IoTDBTreeOperations operations,
                                      Supplier<Map<String, String>> types) {
        this.metricPath = operations.getDatabasePath() + "." + IoTDBSqlUtils.quoteTreeNode(metric);
        this.devices = metricPath + ".*";
        this.operations = operations;
        this.types = types;
    }

    @Override
    public Flux<TimeSeriesData> query(QueryParam queryParam) {
        QueryParamEntity param = IoTDBTimeSeriesService.toEntity(queryParam);
        StringBuilder sql = new StringBuilder("SELECT * FROM ")
            .append(devices)
            .append(where(param.getTerms()))
            .append(orderBy(param.getSorts()));
        if (param.isPaging()) {
            if (param.getPageSize() < 0 || param.getPageIndex() < 0) {
                throw new IllegalArgumentException("Page size and page index must not be negative");
            }
            sql.append(" LIMIT ").append(param.getPageSize())
               .append(" OFFSET ").append((long) param.getPageSize() * param.getPageIndex());
        }
        return operations
            .query(sql.append(" ALIGN BY DEVICE").toString())
            .map(IoTDBTreeTimeSeriesService::toTimeSeriesData);
    }

    @Override
    public Flux<TimeSeriesData> multiQuery(Collection<QueryParam> queries) {
        if (queries == null || queries.isEmpty()) {
            return Flux.empty();
        }
        return Flux.fromIterable(queries).concatMap(this::query);
    }

    @Override
    public Mono<Integer> count(QueryParam queryParam) {
        QueryParamEntity param = IoTDBTimeSeriesService.toEntity(queryParam);
        // Counted per device: value filters cannot be combined with GROUP BY LEVEL (see IoTDBTreeAggregation).
        return operations
            .query("SELECT COUNT(" + IoTDBSqlUtils.quoteTreeNode(ThingsDataConstants.COLUMN_ID) + ") AS total FROM "
                       + devices + where(param.getTerms()) + " ALIGN BY DEVICE")
            .map(row -> CastUtils.castNumber(row.getOrDefault("total", 0)).longValue())
            .reduce(0L, Long::sum)
            .map(Long::intValue);
    }

    @Override
    public <T> Mono<PagerResult<T>> queryPager(QueryParam queryParam, Function<TimeSeriesData, T> mapper) {
        QueryParamEntity param = IoTDBTimeSeriesService.toEntity(queryParam);
        QueryParamEntity countParam = param.clone().noPaging();
        return Mono.zip(
            count(countParam),
            query(param).map(mapper).collectList(),
            (total, data) -> PagerResult.of(total, data, param));
    }

    @Override
    public Flux<AggregationData> aggregation(AggregationQueryParam param) {
        if (param == null || param.getAggColumns() == null || param.getAggColumns().isEmpty()) {
            return Flux.error(new IllegalArgumentException("At least one aggregation column is required"));
        }
        TimeGroup timeGroup = null;
        List<Group> groups = new ArrayList<>();
        for (Group group : param.getGroups()) {
            if (group instanceof TimeGroup) {
                if (timeGroup == null) {
                    timeGroup = (TimeGroup) group;
                }
            } else {
                groups.add(group);
            }
        }
        boolean nativeAggregation = groups.isEmpty() && param
            .getAggColumns()
            .stream()
            .allMatch(column -> column.getAggregation() != Aggregation.DISTINCT_COUNT);
        Flux<AggregationData> result = nativeAggregation
            ? nativeAggregation(param, timeGroup)
            : memoryAggregation(param, timeGroup, groups);
        return param.getLimit() > 0 ? result.take(param.getLimit()) : result;
    }

    // Time buckets are evaluated by IoTDB.
    private Flux<AggregationData> nativeAggregation(AggregationQueryParam param, TimeGroup timeGroup) {
        List<Aggregation> aggregations = new ArrayList<>();
        List<String> columns = new ArrayList<>();
        for (AggregationColumn column : param.getAggColumns()) {
            aggregations.add(column.getAggregation());
            columns.add(column.getProperty());
        }
        List<Term> terms = timeRange(param);
        Interval interval = timeGroup == null ? null : timeGroup.getInterval();
        DateTimeFormatter formatter = formatter(timeGroup);
        return IoTDBTreeAggregation
            .of(aggregations, columns)
            .execute(devices,
                     where(terms),
                     METRIC_LEVEL,
                     interval,
                     interval == null ? param.getStartWithTime() : interval.round(param.getStartWithTime()),
                     param.getEndWithTime() + 1,
                     IoTDBTreeAggregation.hasValueFilter(terms),
                     operations::query)
            .map(row -> {
                Map<String, Object> values = new HashMap<>();
                for (int i = 0; i < param.getAggColumns().size(); i++) {
                    values.put(param.getAggColumns().get(i).getAlias(), row.get(IoTDBTreeAggregation.alias(i)));
                }
                if (timeGroup != null) {
                    values.put(timeGroup.getAlias(), formatTime(row.get(IoTDBTreeAggregation.TIME), formatter));
                }
                return AggregationData.of(values);
            });
    }

    // GROUP BY on measurement values and DISTINCT_COUNT are not available in the Tree model.
    private Flux<AggregationData> memoryAggregation(AggregationQueryParam param, TimeGroup timeGroup, List<Group> groups) {
        DateTimeFormatter formatter = formatter(timeGroup);
        Interval interval = timeGroup == null ? null : timeGroup.getInterval();
        return operations
            .query("SELECT * FROM " + devices + where(timeRange(param)) + " ALIGN BY DEVICE")
            .map(IoTDBTreeTimeSeriesService::toTimeSeriesData)
            .collect(LinkedHashMap<List<Object>, Bucket>::new, (buckets, data) -> {
                List<Object> key = new ArrayList<>(groups.size() + 1);
                key.add(interval == null ? null : interval.round(data.getTimestamp()));
                for (Group group : groups) {
                    key.add(data.getData().get(group.getProperty()));
                }
                buckets.computeIfAbsent(key, ignore -> new Bucket(param.getAggColumns())).add(data.getData());
            })
            .flatMapIterable(buckets -> {
                List<Map.Entry<List<Object>, Bucket>> entries = new ArrayList<>(buckets.entrySet());
                if (interval != null) {
                    entries.sort(Comparator.comparing(entry -> -((Long) entry.getKey().get(0))));
                }
                List<AggregationData> result = new ArrayList<>(entries.size());
                for (Map.Entry<List<Object>, Bucket> entry : entries) {
                    Map<String, Object> values = entry.getValue().result();
                    if (timeGroup != null) {
                        values.put(timeGroup.getAlias(), formatTime(entry.getKey().get(0), formatter));
                    }
                    for (int i = 0; i < groups.size(); i++) {
                        values.put(groups.get(i).getAlias(), entry.getKey().get(i + 1));
                    }
                    result.add(AggregationData.of(values));
                }
                return result;
            });
    }

    @Override
    public Mono<Void> commit(Publisher<TimeSeriesData> data) {
        return save(data);
    }

    @Override
    public Mono<Void> commit(TimeSeriesData data) {
        return save(Flux.just(data));
    }

    @Override
    public Mono<Void> save(Publisher<TimeSeriesData> data) {
        return operations.write(Flux.from(data).map(this::toRecord));
    }

    private IoTDBTreeRecord toRecord(TimeSeriesData data) {
        IoTDBTreeRecord record = new IoTDBTreeRecord(
            metricPath + "." + IoTDBSqlUtils.quoteTreeNode(sequencer.next(data.getTimestamp())), data.getTimestamp());
        Map<String, String> registered = types.get();
        Map<String, Object> values = new LinkedHashMap<>(data.getData());
        values.computeIfAbsent(ThingsDataConstants.COLUMN_ID, ignore -> IDGenerator.RANDOM.generate());
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String name = entry.getKey();
            if (isTimeColumn(name) || entry.getValue() == null) {
                continue;
            }
            String type = registered.get(name);
            record.add(name, type == null ? inferType(entry.getValue()) : type, entry.getValue());
        }
        return record;
    }

    // Unregistered columns are created by IoTDB on first write, using the type of the first value.
    static String inferType(Object value) {
        if (value instanceof Boolean) {
            return "BOOLEAN";
        }
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return "INT32";
        }
        if (value instanceof Long) {
            return "INT64";
        }
        if (value instanceof Float) {
            return "FLOAT";
        }
        if (value instanceof Number) {
            return "DOUBLE";
        }
        return "STRING";
    }

    private static TimeSeriesData toTimeSeriesData(Map<String, Object> row) {
        Map<String, Object> data = new LinkedHashMap<>(row);
        Object time = data.remove("time");
        data.remove("Device");
        long timestamp = time instanceof Number ? ((Number) time).longValue() : CastUtils.castDate(time).getTime();
        data.putIfAbsent(ThingsDataConstants.COLUMN_TIMESTAMP, timestamp);
        return TimeSeriesData.of(timestamp, data);
    }

    private static boolean isTimeColumn(String name) {
        return ThingsDataConstants.COLUMN_TIMESTAMP.equals(name) || "time".equalsIgnoreCase(name)
            || "_ts".equalsIgnoreCase(name);
    }

    private static String where(List<Term> terms) {
        String where = IoTDBSqlUtils.buildTreeWhere(terms);
        return where.isEmpty() ? "" : " " + where;
    }

    private static List<Term> timeRange(AggregationQueryParam param) {
        List<Term> terms = new ArrayList<>();
        if (param.getQueryParam() != null && param.getQueryParam().getTerms() != null) {
            terms.addAll(param.getQueryParam().getTerms());
        }
        Term from = new Term();
        from.setColumn(ThingsDataConstants.COLUMN_TIMESTAMP);
        from.setTermType("gte");
        from.setValue(param.getStartWithTime());
        terms.add(from);
        Term to = new Term();
        to.setColumn(ThingsDataConstants.COLUMN_TIMESTAMP);
        to.setTermType("lte");
        to.setValue(param.getEndWithTime());
        terms.add(to);
        return terms;
    }

    private static String orderBy(List<Sort> sorts) {
        StringJoiner orderBy = new StringJoiner(", ", " ORDER BY ", "");
        if (sorts != null) {
            for (Sort sort : sorts) {
                if (sort == null || sort.getName() == null || sort.getName().trim().isEmpty()) {
                    continue;
                }
                String direction = sort.getOrder() == null ? "ASC" : sort.getOrder().trim().toUpperCase(Locale.ROOT);
                if (!"ASC".equals(direction) && !"DESC".equals(direction)) {
                    throw new IllegalArgumentException("Unsupported sort order: " + sort.getOrder());
                }
                orderBy.add((isTimeColumn(sort.getName()) ? "TIME" : IoTDBSqlUtils.quoteTreeNode(sort.getName()))
                                + " " + direction);
            }
        }
        return orderBy.length() == " ORDER BY ".length() ? " ORDER BY TIME DESC" : orderBy.toString();
    }

    private static DateTimeFormatter formatter(TimeGroup timeGroup) {
        return timeGroup == null || timeGroup.getFormat() == null
            ? null
            : DateTimeFormatter.ofPattern(timeGroup.getFormat(), Locale.ROOT).withZone(ZoneId.systemDefault());
    }

    private static Object formatTime(Object time, DateTimeFormatter formatter) {
        if (time == null || formatter == null) {
            return time;
        }
        long epoch = time instanceof Number ? ((Number) time).longValue() : CastUtils.castDate(time).getTime();
        return formatter.format(Instant.ofEpochMilli(epoch));
    }

    /**
     * Accumulates the aggregation columns of one group in memory.
     */
    private static final class Bucket {
        private final List<AggregationColumn> columns;
        private final long[] counts;
        private final long[] numericCounts;
        private final double[] sums;
        private final Double[] minimums;
        private final Double[] maximums;
        private final List<Set<Object>> distinct = new ArrayList<>();

        private Bucket(List<AggregationColumn> columns) {
            this.columns = columns;
            this.counts = new long[columns.size()];
            this.numericCounts = new long[columns.size()];
            this.sums = new double[columns.size()];
            this.minimums = new Double[columns.size()];
            this.maximums = new Double[columns.size()];
            for (int i = 0; i < columns.size(); i++) {
                distinct.add(new HashSet<>());
            }
        }

        private void add(Map<String, Object> row) {
            for (int i = 0; i < columns.size(); i++) {
                Object value = row.get(columns.get(i).getProperty());
                if (value == null) {
                    continue;
                }
                counts[i]++;
                distinct.get(i).add(value);
                if (value instanceof Number) {
                    double number = ((Number) value).doubleValue();
                    numericCounts[i]++;
                    sums[i] += number;
                    minimums[i] = minimums[i] == null ? number : Math.min(minimums[i], number);
                    maximums[i] = maximums[i] == null ? number : Math.max(maximums[i], number);
                }
            }
        }

        private Map<String, Object> result() {
            Map<String, Object> values = new HashMap<>();
            for (int i = 0; i < columns.size(); i++) {
                AggregationColumn column = columns.get(i);
                Object value;
                switch (column.getAggregation()) {
                    case COUNT:
                        value = counts[i];
                        break;
                    case DISTINCT_COUNT:
                        value = distinct.get(i).size();
                        break;
                    case SUM:
                        value = sums[i];
                        break;
                    case AVG:
                        value = numericCounts[i] == 0 ? null : sums[i] / numericCounts[i];
                        break;
                    case MIN:
                        value = minimums[i];
                        break;
                    case MAX:
                        value = maximums[i];
                        break;
                    default:
                        throw new UnsupportedOperationException(
                            "IoTDB Tree aggregation does not support " + column.getAggregation());
                }
                values.put(column.getAlias(), value);
            }
            return values;
        }
    }
}
