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

import org.hswebframework.ezorm.core.param.Term;
import org.hswebframework.ezorm.core.param.TermType;
import org.hswebframework.web.api.crud.entity.PagerResult;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;
import org.jetlinks.core.metadata.PropertyMetadata;
import org.jetlinks.community.Interval;
import org.jetlinks.community.iotdb.IoTDBOperations;
import org.jetlinks.community.iotdb.IoTDBRowSequencer;
import org.jetlinks.community.iotdb.SchemaColumn;
import org.jetlinks.community.iotdb.utils.IoTDBQueryUtils;
import org.jetlinks.community.iotdb.utils.IoTDBSqlUtils;
import org.jetlinks.community.things.data.PropertyAggregation;
import org.jetlinks.community.things.data.ThingsDataConstants;
import org.jetlinks.community.things.data.operations.AbstractDDLOperations;
import org.jetlinks.community.timeseries.TimeSeriesData;
import org.jetlinks.community.timeseries.query.Aggregation;
import org.jetlinks.reactor.ql.utils.CastUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Table model layout: one table per metric. The thing id (and the property id for row-mode properties)
 * are TAG columns, so each thing/property is one IoTDB device; everything else is a FIELD. Logs and events
 * also get the {@link IoTDBRowSequencer#COLUMN} TAG so that rows of one thing in the same millisecond are kept.
 */
final class IoTDBTableThingDataHelper extends IoTDBThingDataHelper {

    private final IoTDBOperations operations;
    private final Map<String, Set<String>> registeredTags = new ConcurrentHashMap<>();
    private final Map<String, IoTDBRowSequencer> sequencers = new ConcurrentHashMap<>();

    IoTDBTableThingDataHelper(IoTDBOperations operations) {
        this.operations = operations;
    }

    @Override
    Mono<Void> registerMetric(AbstractDDLOperations.MetricType metricType,
                              String metric,
                              List<PropertyMetadata> properties,
                              boolean rowMode,
                              String thingIdColumn) {
        boolean propertyRows = isPropertyRows(metricType, rowMode);
        Map<String, SchemaColumn> columns = new LinkedHashMap<>();
        addColumn(columns, thingIdColumn, "STRING", true);
        if (propertyRows) {
            addColumn(columns, ThingsDataConstants.COLUMN_PROPERTY_ID, "STRING", true);
        }
        boolean sequenced = isSequenced(metricType);
        if (sequenced) {
            addColumn(columns, IoTDBRowSequencer.COLUMN, "STRING", true);
        }
        // The row id is unique per message, so it must not be a TAG: that would create one device per row.
        addColumn(columns, ThingsDataConstants.COLUMN_ID, "STRING", false);
        for (PropertyMetadata property : properties) {
            String name = property.getId();
            if (isTimeColumn(name)) {
                continue;
            }
            addColumn(columns, name, typeOf(property.getValueType()), false);
        }
        return operations.ensureTable(metric, new ArrayList<>(columns.values()))
            .then(Mono.fromRunnable(() -> {
                metadataManager.register(metric, properties);
                Set<String> tags = new LinkedHashSet<>();
                columns.values().stream().filter(SchemaColumn::isTag).map(SchemaColumn::getName).forEach(tags::add);
                registeredTags.put(metric, Set.copyOf(tags));
                if (sequenced) {
                    sequencers.putIfAbsent(metric, new IoTDBRowSequencer());
                } else {
                    sequencers.remove(metric);
                }
            }));
    }

    private static void addColumn(Map<String, SchemaColumn> columns,
                                  String name,
                                  String type,
                                  boolean tag) {
        if (name == null || name.isEmpty() || "time".equalsIgnoreCase(name)) {
            return;
        }
        // Columns added first win: TAG columns are declared before the metadata properties.
        columns.putIfAbsent(name, new SchemaColumn(name, tag ? "STRING" : type, tag));
    }

    @Override
    Mono<Void> doSave(String metric, Flux<TimeSeriesData> data) {
        Set<String> tagColumns = registeredTags.get(metric);
        if (tagColumns == null || tagColumns.isEmpty()) {
            return Mono.error(new IllegalStateException("IoTDB schema has not been registered for metric: " + metric));
        }
        IoTDBRowSequencer sequencer = sequencers.get(metric);
        return operations.write(metric, data.map(row -> toRow(row, sequencer)), tagColumns);
    }

    private static TimeSeriesData toRow(TimeSeriesData data, IoTDBRowSequencer sequencer) {
        Map<String, Object> values = new LinkedHashMap<>(data.getData());
        values.remove(ThingsDataConstants.COLUMN_TIMESTAMP);
        values.remove("time");
        if (sequencer != null) {
            values.put(IoTDBRowSequencer.COLUMN, sequencer.next(data.getTimestamp()));
        }
        return TimeSeriesData.of(data.getTimestamp(), values);
    }

    @Override
    Flux<TimeSeriesData> doQuery(String metric, QueryParamEntity param) {
        QueryParamEntity prepared = prepareQuery(metric, param);
        String sql = IoTDBQueryUtils.buildSelectSql(metric, prepared, (List<Term>) null, operations.getDatabase());
        return operations.query(sql).map(IoTDBTableThingDataHelper::convert);
    }

    private static TimeSeriesData convert(Map<String, Object> row) {
        TimeSeriesData data = IoTDBQueryUtils.convertToTimeSeriesData(row);
        data.getData().remove(IoTDBRowSequencer.COLUMN);
        return data;
    }

    @Override
    <T> Mono<PagerResult<T>> doQueryPage(String metric,
                                         QueryParamEntity param,
                                         Function<TimeSeriesData, T> mapper) {
        QueryParamEntity prepared = prepareQuery(metric, param);
        String countSql = IoTDBQueryUtils.buildCountSql(metric, prepared, (List<Term>) null, operations.getDatabase());
        String selectSql = IoTDBQueryUtils.buildSelectSql(metric, prepared, (List<Term>) null, operations.getDatabase());
        Mono<Integer> count = operations.query(countSql)
            .singleOrEmpty()
            .map(row -> CastUtils.castNumber(row.getOrDefault("total", 0)).intValue())
            .defaultIfEmpty(0);
        Mono<List<T>> data = operations.query(selectSql)
            .map(IoTDBTableThingDataHelper::convert)
            .map(mapper)
            .collectList();
        return Mono.zip(count, data, (total, rows) -> PagerResult.of(total, rows, param));
    }

    @Override
    protected Flux<Map<String, Object>> aggregationQuery(String metric,
                                                         QueryParamEntity filter,
                                                         Date from,
                                                         Date to,
                                                         Interval interval,
                                                         PropertyAggregation property,
                                                         boolean rowMode) {
        String field = rowMode
            ? (property.getAgg() == Aggregation.COUNT ? ThingsDataConstants.COLUMN_PROPERTY_ID : ThingsDataConstants.COLUMN_PROPERTY_NUMBER_VALUE)
            : property.getProperty();
        String aggregate = aggregationFunction(property.getAgg(), field);
        List<Term> extraTerms = new ArrayList<>();
        extraTerms.add(Term.of(ThingsDataConstants.COLUMN_TIMESTAMP, TermType.btw, Arrays.asList(from, to)));
        if (rowMode) {
            extraTerms.add(Term.of(ThingsDataConstants.COLUMN_PROPERTY_ID, TermType.eq, property.getProperty()));
        }
        String where = combineWhere(filter == null ? null : prepareQuery(metric, filter).getTerms(), extraTerms);
        String table = IoTDBSqlUtils.quoteQualifiedIdentifier(
            operations.getDatabase() + "." + IoTDBSqlUtils.encodeMetricName(metric));
        String alias = IoTDBSqlUtils.quoteIdentifier(IoTDBSqlUtils.encodeColumnName(property.getAlias()));
        StringBuilder sql = new StringBuilder("SELECT ")
            .append(aggregate)
            .append(" AS ").append(alias)
            .append(" FROM ").append(table)
            .append(where);
        if (interval != null) {
            String timeGroup = IoTDBSqlUtils.timeBucket(interval, interval.round(from.getTime()));
            sql.insert("SELECT ".length(), timeGroup + " AS \"_ts\", ");
            sql.append(" GROUP BY ").append(timeGroup);
        }
        return operations.query(sql.toString());
    }

    private static String aggregationFunction(Aggregation aggregation, String field) {
        if (aggregation == Aggregation.NONE) {
            throw new UnsupportedOperationException("IoTDB does not support the NONE aggregation");
        }
        String column = IoTDBSqlUtils.quoteQualifiedIdentifier(IoTDBSqlUtils.encodeColumnName(field));
        switch (aggregation) {
            case COUNT:
                return "count(" + column + ")";
            case DISTINCT_COUNT:
                return "count(distinct " + column + ")";
            case AVG:
                return "avg(" + column + ")";
            case MAX:
                return "max(" + column + ")";
            case MIN:
                return "min(" + column + ")";
            case SUM:
                return "sum(" + column + ")";
            default:
                throw new UnsupportedOperationException("IoTDB does not support aggregation: " + aggregation);
        }
    }

    private static String combineWhere(List<Term> terms, List<Term> extraTerms) {
        String where = IoTDBSqlUtils.buildWhere(terms);
        String extra = IoTDBSqlUtils.buildWhere(extraTerms);
        if (where.isEmpty()) {
            return extra.isEmpty() ? "" : " " + extra;
        }
        if (extra.isEmpty()) {
            return " " + where;
        }
        return " " + where + " AND " + extra.substring("WHERE ".length());
    }
}
