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
package org.jetlinks.community.iotdb.things;

import org.hswebframework.ezorm.core.param.Sort;
import org.hswebframework.ezorm.core.param.Term;
import org.hswebframework.ezorm.core.param.TermType;
import org.hswebframework.web.api.crud.entity.PagerResult;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;
import org.jetlinks.core.metadata.PropertyMetadata;
import org.jetlinks.community.Interval;
import org.jetlinks.community.iotdb.IoTDBRowSequencer;
import org.jetlinks.community.iotdb.IoTDBTreeOperations;
import org.jetlinks.community.iotdb.IoTDBTreeRecord;
import org.jetlinks.community.iotdb.utils.IoTDBSqlUtils;
import org.jetlinks.community.iotdb.utils.IoTDBTreeAggregation;
import org.jetlinks.community.things.data.PropertyAggregation;
import org.jetlinks.community.things.data.ThingsDataConstants;
import org.jetlinks.community.things.data.operations.AbstractDDLOperations;
import org.jetlinks.community.timeseries.TimeSeriesData;
import org.jetlinks.community.timeseries.query.Aggregation;
import org.jetlinks.reactor.ql.utils.CastUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Tree model layout: {@code root.{database}.{metric}.{thingId}} is one aligned device per thing. Row-mode
 * property data adds the property id as one more level: {@code root.{database}.{metric}.{thingId}.{property}};
 * logs and events add the {@link IoTDBRowSequencer row sequence} instead, so that rows of one thing in the same
 * millisecond are kept. The thing id and property id live only in the path; the remaining columns are measurements.
 */
final class IoTDBTreeThingDataHelper extends IoTDBThingDataHelper {

    // root(0).database(1).metric(2): aggregations merge every device of a metric at this level.
    static final int METRIC_LEVEL = 2;
    private static final int THING_LEVEL = 3;
    private static final int PROPERTY_LEVEL = 4;

    private final IoTDBTreeOperations operations;
    private final Map<String, TreeMetric> metrics = new ConcurrentHashMap<>();
    private final Map<String, IoTDBRowSequencer> sequencers = new ConcurrentHashMap<>();

    IoTDBTreeThingDataHelper(IoTDBTreeOperations operations) {
        this.operations = operations;
    }

    @Override
    Mono<Void> registerMetric(AbstractDDLOperations.MetricType metricType,
                              String metric,
                              List<PropertyMetadata> properties,
                              boolean rowMode,
                              String thingIdColumn) {
        boolean propertyRows = isPropertyRows(metricType, rowMode);
        Map<String, String> types = new LinkedHashMap<>();
        types.put(ThingsDataConstants.COLUMN_ID, "STRING");
        for (PropertyMetadata property : properties) {
            String name = property.getId();
            if (name == null || name.isEmpty() || isTimeColumn(name) || name.equals(thingIdColumn)
                || propertyRows && ThingsDataConstants.COLUMN_PROPERTY_ID.equals(name)) {
                continue;
            }
            types.putIfAbsent(name, typeOf(property.getValueType()));
        }
        TreeMetric treeMetric = new TreeMetric(metric, thingIdColumn, propertyRows, isSequenced(metricType), types);
        // Measurements are created on first write with these types, so only the database is created here.
        return operations.ensureDatabase()
            .then(Mono.fromRunnable(() -> {
                metadataManager.register(metric, properties);
                metrics.put(metric, treeMetric);
                if (treeMetric.sequenced) {
                    sequencers.putIfAbsent(metric, new IoTDBRowSequencer());
                }
            }));
    }

    @Override
    Mono<Void> doSave(String metric, Flux<TimeSeriesData> data) {
        TreeMetric treeMetric = metrics.get(metric);
        if (treeMetric == null) {
            return Mono.error(new IllegalStateException("IoTDB schema has not been registered for metric: " + metric));
        }
        return operations.write(data.map(row -> toRecord(treeMetric, row)));
    }

    private IoTDBTreeRecord toRecord(TreeMetric metric, TimeSeriesData row) {
        Map<String, Object> values = row.getData() == null ? Collections.emptyMap() : row.getData();
        String thingId = requiredNode(values, metric.thingIdColumn);
        String device = devicePath(metric.name) + "." + IoTDBSqlUtils.quoteTreeNode(thingId);
        if (metric.propertyRows) {
            device += "." + IoTDBSqlUtils.quoteTreeNode(requiredNode(values, ThingsDataConstants.COLUMN_PROPERTY_ID));
        } else if (metric.sequenced) {
            device += "." + IoTDBSqlUtils.quoteTreeNode(
                sequencers.computeIfAbsent(metric.name, ignore -> new IoTDBRowSequencer()).next(row.getTimestamp()));
        }
        IoTDBTreeRecord record = new IoTDBTreeRecord(device, row.getTimestamp());
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            String name = entry.getKey();
            if (isTimeColumn(name) || metric.isPathColumn(name)) {
                continue;
            }
            String type = metric.types.get(name);
            if (type == null) {
                throw new IllegalArgumentException("No registered IoTDB schema column for " + name);
            }
            record.add(name, type, entry.getValue());
        }
        return record;
    }

    private static String requiredNode(Map<String, Object> values, String column) {
        Object value = values.get(column);
        if (value == null || String.valueOf(value).isEmpty()) {
            throw new IllegalArgumentException("IoTDB tree path column " + column + " must not be empty");
        }
        return String.valueOf(value);
    }

    private String devicePath(String metric) {
        return operations.getDatabasePath() + "." + IoTDBSqlUtils.quoteTreeNode(metric);
    }

    @Override
    Flux<TimeSeriesData> doQuery(String metric, QueryParamEntity param) {
        TreeMetric treeMetric = metricOrDefault(metric);
        QueryParamEntity prepared = prepareQuery(metric, param);
        TreeQuery query = TreeQuery.of(this, treeMetric, prepared.getTerms());
        if (query.isEmpty()) {
            return Flux.empty();
        }
        return operations
            .query(selectSql(treeMetric, query, prepared))
            .map(row -> toTimeSeriesData(treeMetric, row));
    }

    @Override
    <T> Mono<PagerResult<T>> doQueryPage(String metric,
                                         QueryParamEntity param,
                                         Function<TimeSeriesData, T> mapper) {
        TreeMetric treeMetric = metricOrDefault(metric);
        QueryParamEntity prepared = prepareQuery(metric, param);
        TreeQuery query = TreeQuery.of(this, treeMetric, prepared.getTerms());
        if (query.isEmpty()) {
            return Mono.just(PagerResult.of(0, new ArrayList<>(), param));
        }
        Mono<Integer> count = operations
            .query("SELECT COUNT(" + IoTDBSqlUtils.quoteTreeNode(ThingsDataConstants.COLUMN_ID) + ") FROM "
                       + query.from() + query.where() + " ALIGN BY DEVICE")
            .map(IoTDBTreeThingDataHelper::firstValue)
            .reduce(0L, (total, value) -> total + CastUtils.castNumber(value).longValue())
            .map(Long::intValue);
        Mono<List<T>> data = operations
            .query(selectSql(treeMetric, query, prepared))
            .map(row -> mapper.apply(toTimeSeriesData(treeMetric, row)))
            .collectList();
        return Mono.zip(count, data, (total, rows) -> PagerResult.of(total, rows, param));
    }

    private String selectSql(TreeMetric metric, TreeQuery query, QueryParamEntity param) {
        StringBuilder sql = new StringBuilder("SELECT * FROM ")
            .append(query.from())
            .append(query.where())
            .append(orderBy(metric, param.getSorts()));
        if (param.isPaging()) {
            if (param.getPageSize() < 0 || param.getPageIndex() < 0) {
                throw new IllegalArgumentException("Page size and page index must not be negative");
            }
            sql.append(" LIMIT ").append(param.getPageSize())
               .append(" OFFSET ").append((long) param.getPageSize() * param.getPageIndex());
        }
        return sql.append(" ALIGN BY DEVICE").toString();
    }

    static String orderBy(TreeMetric metric, List<Sort> sorts) {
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
                String name = sort.getName();
                if (isTimeColumn(name) || "_ts".equalsIgnoreCase(name)) {
                    orderBy.add("TIME " + direction);
                } else if (metric.isPathColumn(name)) {
                    orderBy.add("DEVICE " + direction);
                } else {
                    orderBy.add(IoTDBSqlUtils.quoteTreeNode(name) + " " + direction);
                }
            }
        }
        return orderBy.length() == " ORDER BY ".length() ? " ORDER BY TIME DESC" : orderBy.toString();
    }

    private static TimeSeriesData toTimeSeriesData(TreeMetric metric, Map<String, Object> row) {
        Map<String, Object> data = new LinkedHashMap<>(row);
        Object time = data.remove("time");
        Object device = data.remove("Device");
        if (device != null) {
            List<String> nodes = IoTDBSqlUtils.parseTreePath(String.valueOf(device));
            if (nodes.size() > THING_LEVEL) {
                data.put(metric.thingIdColumn, nodes.get(THING_LEVEL));
            }
            if (metric.propertyRows && nodes.size() > PROPERTY_LEVEL) {
                data.put(ThingsDataConstants.COLUMN_PROPERTY_ID, nodes.get(PROPERTY_LEVEL));
            }
        }
        long timestamp = time instanceof Number ? ((Number) time).longValue() : CastUtils.castDate(time).getTime();
        return TimeSeriesData.of(timestamp, data);
    }

    private static Object firstValue(Map<String, Object> row) {
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (!"time".equals(entry.getKey()) && !"Device".equals(entry.getKey())) {
                return entry.getValue() == null ? 0 : entry.getValue();
            }
        }
        return 0;
    }

    @Override
    protected Flux<Map<String, Object>> aggregationQuery(String metric,
                                                         QueryParamEntity filter,
                                                         Date from,
                                                         Date to,
                                                         Interval interval,
                                                         PropertyAggregation property,
                                                         boolean rowMode) {
        TreeMetric treeMetric = metricOrDefault(metric);
        String field;
        if (rowMode) {
            field = property.getAgg() == Aggregation.COUNT
                ? ThingsDataConstants.COLUMN_ID
                : ThingsDataConstants.COLUMN_PROPERTY_NUMBER_VALUE;
        } else {
            field = property.getProperty();
        }
        List<Term> terms = new ArrayList<>();
        if (filter != null && filter.getTerms() != null) {
            terms.addAll(prepareQuery(metric, filter).getTerms());
        }
        terms.add(Term.of(ThingsDataConstants.COLUMN_TIMESTAMP, TermType.btw, Arrays.asList(from, to)));
        if (treeMetric.propertyRows) {
            terms.add(Term.of(ThingsDataConstants.COLUMN_PROPERTY_ID, TermType.eq, property.getProperty()));
        }
        TreeQuery query = TreeQuery.of(this, treeMetric, terms);
        if (query.isEmpty()) {
            return Flux.empty();
        }
        String alias = property.getAlias();
        return IoTDBTreeAggregation
            .of(List.of(property.getAgg()), List.of(field))
            .execute(query.from(),
                     query.where(),
                     METRIC_LEVEL,
                     interval,
                     // Same calendar alignment as ThingsDataUtils.prepareAggregationData; the end is exclusive.
                     interval == null ? from.getTime() : interval.round(from.getTime()),
                     to.getTime() + 1,
                     query.hasValueFilter(),
                     operations::query)
            .map(row -> {
                Map<String, Object> result = new LinkedHashMap<>();
                if (row.containsKey(IoTDBTreeAggregation.TIME)) {
                    result.put("time", row.get(IoTDBTreeAggregation.TIME));
                }
                result.put(alias, row.get(IoTDBTreeAggregation.alias(0)));
                return result;
            });
    }

    private TreeMetric metricOrDefault(String metric) {
        TreeMetric treeMetric = metrics.get(metric);
        if (treeMetric == null) {
            throw new IllegalStateException("IoTDB schema has not been registered for metric: " + metric);
        }
        return treeMetric;
    }

    static final class TreeMetric {
        final String name;
        final String thingIdColumn;
        final boolean propertyRows;
        final boolean sequenced;
        final Map<String, String> types;

        TreeMetric(String name,
                   String thingIdColumn,
                   boolean propertyRows,
                   boolean sequenced,
                   Map<String, String> types) {
            this.name = name;
            this.thingIdColumn = Objects.requireNonNull(thingIdColumn, "thingIdColumn");
            this.propertyRows = propertyRows;
            this.sequenced = sequenced && !propertyRows;
            this.types = Map.copyOf(types);
        }

        boolean isPathColumn(String column) {
            return thingIdColumn.equals(column)
                || propertyRows && ThingsDataConstants.COLUMN_PROPERTY_ID.equals(column);
        }
    }

    /**
     * Splits query terms into FROM paths (eq/in terms on the thing id and property id) and a WHERE clause
     * for the measurements. Path columns can only be used in AND-combined eq/in terms, since the Tree model
     * cannot filter on path nodes in WHERE.
     */
    static final class TreeQuery {
        private final List<String> paths;
        private final List<Term> terms;

        private TreeQuery(List<String> paths, List<Term> terms) {
            this.paths = paths;
            this.terms = terms;
        }

        static TreeQuery of(IoTDBTreeThingDataHelper helper, TreeMetric metric, List<Term> source) {
            return of(helper.devicePath(metric.name), metric, source);
        }

        static TreeQuery of(String metricPath, TreeMetric metric, List<Term> source) {
            Map<String, Set<String>> nodes = new LinkedHashMap<>();
            List<Term> remaining = extract(metric, source, nodes, true);
            List<String> things = nodeValues(nodes.get(metric.thingIdColumn));
            List<String> properties = metric.propertyRows
                ? nodeValues(nodes.get(ThingsDataConstants.COLUMN_PROPERTY_ID))
                : List.of();
            List<String> paths = new ArrayList<>();
            boolean empty = things != null && things.isEmpty()
                || metric.propertyRows && properties != null && properties.isEmpty();
            if (!empty) {
                for (String thing : things == null ? List.of("*") : things) {
                    String path = metricPath + "." + thing;
                    if (!metric.propertyRows) {
                        paths.add(metric.sequenced ? path + ".*" : path);
                        continue;
                    }
                    for (String property : properties == null ? List.of("*") : properties) {
                        paths.add(path + "." + property);
                    }
                }
            }
            return new TreeQuery(paths, remaining);
        }

        private static List<String> nodeValues(Set<String> values) {
            if (values == null) {
                return null;
            }
            List<String> quoted = new ArrayList<>(values.size());
            for (String value : values) {
                quoted.add(IoTDBSqlUtils.quoteTreeNode(value));
            }
            return quoted;
        }

        private static List<Term> extract(TreeMetric metric,
                                          List<Term> terms,
                                          Map<String, Set<String>> nodes,
                                          boolean andContext) {
            if (terms == null || terms.isEmpty()) {
                return new ArrayList<>();
            }
            boolean pureAnd = andContext && isPureAnd(terms);
            List<Term> remaining = new ArrayList<>(terms.size());
            for (Term term : terms) {
                if (term == null) {
                    continue;
                }
                if (term.getColumn() != null && metric.isPathColumn(term.getColumn())) {
                    String type = term.getTermType() == null ? "" : term.getTermType().toLowerCase(Locale.ROOT);
                    if (!pureAnd || !(TermType.eq.equals(type) || "is".equals(type) || TermType.in.equals(type))) {
                        throw new UnsupportedOperationException(
                            "IoTDB Tree model only supports AND-combined eq/in filters on " + term.getColumn());
                    }
                    Set<String> values = new LinkedHashSet<>(pathValues(term.getValue(), TermType.in.equals(type)));
                    nodes.merge(term.getColumn(), values, (left, right) -> {
                        left.retainAll(right);
                        return left;
                    });
                    continue;
                }
                if (term.getTerms() != null && !term.getTerms().isEmpty()) {
                    Term nested = term.clone();
                    nested.setTerms(extract(metric, term.getTerms(), nodes, pureAnd));
                    if (nested.getTerms().isEmpty() && nested.getColumn() == null) {
                        continue;
                    }
                    remaining.add(nested);
                    continue;
                }
                remaining.add(term);
            }
            return remaining;
        }

        private static boolean isPureAnd(List<Term> terms) {
            for (int i = 1; i < terms.size(); i++) {
                Term term = terms.get(i);
                if (term != null && term.getType() == Term.Type.or) {
                    return false;
                }
            }
            return true;
        }

        private static List<String> pathValues(Object value, boolean multiple) {
            List<String> values = new ArrayList<>();
            if (value == null) {
                return values;
            }
            if (value instanceof Collection<?>) {
                for (Object item : (Collection<?>) value) {
                    if (item != null) {
                        values.add(String.valueOf(item));
                    }
                }
            } else if (value.getClass().isArray()) {
                for (int i = 0; i < Array.getLength(value); i++) {
                    Object item = Array.get(value, i);
                    if (item != null) {
                        values.add(String.valueOf(item));
                    }
                }
            } else if (multiple && value instanceof String) {
                for (String part : ((String) value).split(",")) {
                    if (!part.trim().isEmpty()) {
                        values.add(part.trim());
                    }
                }
            } else {
                values.add(String.valueOf(value));
            }
            return values;
        }

        boolean isEmpty() {
            return paths.isEmpty();
        }

        String from() {
            return String.join(", ", paths);
        }

        String where() {
            String where = IoTDBSqlUtils.buildTreeWhere(terms);
            return where.isEmpty() ? "" : " " + where;
        }

        boolean hasValueFilter() {
            return IoTDBTreeAggregation.hasValueFilter(terms);
        }
    }
}
