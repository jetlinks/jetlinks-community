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
import org.hswebframework.web.api.crud.entity.PagerResult;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;
import org.jetlinks.core.metadata.Converter;
import org.jetlinks.core.metadata.DataType;
import org.jetlinks.core.metadata.PropertyMetadata;
import org.jetlinks.core.metadata.types.ArrayType;
import org.jetlinks.core.metadata.types.BooleanType;
import org.jetlinks.core.metadata.types.DateTimeType;
import org.jetlinks.core.metadata.types.DoubleType;
import org.jetlinks.core.metadata.types.FloatType;
import org.jetlinks.core.metadata.types.GeoType;
import org.jetlinks.core.metadata.types.IntType;
import org.jetlinks.core.metadata.types.LongType;
import org.jetlinks.core.metadata.types.NumberType;
import org.jetlinks.core.metadata.types.ObjectType;
import org.jetlinks.community.Interval;
import org.jetlinks.community.things.data.AggregationRequest;
import org.jetlinks.community.things.data.DefaultMetricMetadataManager;
import org.jetlinks.community.things.data.MetricMetadataManager;
import org.jetlinks.community.things.data.PropertyAggregation;
import org.jetlinks.community.things.data.ThingsDataConstants;
import org.jetlinks.community.things.data.ThingsDataUtils;
import org.jetlinks.community.things.data.operations.AbstractDDLOperations;
import org.jetlinks.community.timeseries.TimeSeriesData;
import org.jetlinks.community.timeseries.query.AggregationData;
import org.jetlinks.reactor.ql.utils.CastUtils;
import org.springframework.util.CollectionUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.function.Function;

/**
 * Thing data access shared by the row-mode and column-mode strategies. The Table and Tree model
 * implementations only differ in how metrics are laid out and how SQL is rendered.
 */
abstract class IoTDBThingDataHelper {

    protected final MetricMetadataManager metadataManager = new DefaultMetricMetadataManager();

    abstract Mono<Void> registerMetric(AbstractDDLOperations.MetricType metricType,
                                       String metric,
                                       List<PropertyMetadata> properties,
                                       boolean rowMode,
                                       String thingIdColumn);

    abstract Mono<Void> doSave(String metric, Flux<TimeSeriesData> data);

    Mono<Void> doSave(String metric, TimeSeriesData data) {
        return doSave(metric, Flux.just(data));
    }

    abstract Flux<TimeSeriesData> doQuery(String metric, QueryParamEntity param);

    abstract <T> Mono<PagerResult<T>> doQueryPage(String metric,
                                                  QueryParamEntity param,
                                                  Function<TimeSeriesData, T> mapper);

    /**
     * Runs one aggregation. Rows must contain the aggregated value under {@code property.getAlias()}
     * and, when {@code interval} is set, the bucket start under {@code time} or {@code _ts}.
     */
    protected abstract Flux<Map<String, Object>> aggregationQuery(String metric,
                                                                  QueryParamEntity filter,
                                                                  Date from,
                                                                  Date to,
                                                                  Interval interval,
                                                                  PropertyAggregation property,
                                                                  boolean rowMode);

    Flux<AggregationData> aggregate(String metric,
                                    QueryParamEntity filter,
                                    Date from,
                                    Date to,
                                    Interval interval,
                                    String format,
                                    int limit,
                                    PropertyAggregation[] properties,
                                    boolean rowMode) {
        if (properties == null || properties.length == 0) {
            return Flux.error(new IllegalArgumentException("At least one IoTDB aggregation property is required"));
        }
        if (interval == null) {
            Map<String, Object> values = new LinkedHashMap<>();
            for (PropertyAggregation property : properties) {
                values.put(property.getAlias(), property.getDefaultValue());
            }
            return Flux.fromArray(properties)
                .concatMap(property -> aggregationQuery(metric, filter, from, to, null, property, rowMode)
                    .next()
                    .doOnNext(row -> {
                        Object value = row.get(property.getAlias());
                        if (value != null) {
                            values.put(property.getAlias(), value);
                        }
                    })
                    .then())
                .then(Mono.fromSupplier(() -> AggregationData.of(values)))
                .flux();
        }

        NavigableMap<Long, Map<String, Object>> prepared = ThingsDataUtils.prepareAggregationData(
            new AggregationRequest(interval, format, from, to, limit, filter), properties);
        return Flux.fromArray(properties)
            .concatMap(property -> aggregationQuery(metric, filter, from, to, interval, property, rowMode)
                .doOnNext(row -> {
                    Object value = row.get(property.getAlias());
                    if (value == null) {
                        return;
                    }
                    long bucket = interval.round(timestamp(row));
                    Map<String, Object> target = ThingsDataUtils.findAggregationData(bucket, prepared);
                    if (target != null) {
                        target.put(property.getAlias(), value);
                    }
                })
                .then())
            .thenMany(Flux.fromIterable(prepared.values()).map(AggregationData::of).take(limit));
    }

    /**
     * Converts term values with the registered property types, e.g. "1" to 1 for numeric properties.
     */
    protected QueryParamEntity prepareQuery(String metric, QueryParamEntity source) {
        QueryParamEntity prepared = source == null ? QueryParamEntity.of() : source.clone();
        if (CollectionUtils.isEmpty(prepared.getTerms())) {
            return prepared;
        }
        List<Term> terms = new ArrayList<>(prepared.getTerms().size());
        for (Term term : prepared.getTerms()) {
            terms.add(prepareTerm(metric, term));
        }
        prepared.setTerms(terms);
        return prepared;
    }

    private Term prepareTerm(String metric, Term source) {
        Term term = source.clone();
        if (term.getTerms() != null && !term.getTerms().isEmpty()) {
            List<Term> children = new ArrayList<>(term.getTerms().size());
            for (Term child : term.getTerms()) {
                children.add(prepareTerm(metric, child));
            }
            term.setTerms(children);
        }
        if (term.getColumn() == null) {
            return term;
        }
        metadataManager.getColumn(metric, term.getColumn())
            .map(PropertyMetadata::getValueType)
            .filter(Converter.class::isInstance)
            .map(Converter.class::cast)
            .ifPresent(converter -> {
                String type = term.getTermType() == null ? "" : term.getTermType().toLowerCase();
                if (Set.of("in", "nin", "btw", "nbtw").contains(type)) {
                    term.setValue(convertCollection(term.getValue(), converter));
                } else if (term.getValue() != null) {
                    term.setValue(converter.convert(term.getValue()));
                }
            });
        return term;
    }

    private static Object convertCollection(Object value, Converter<?> converter) {
        if (value instanceof Collection<?>) {
            List<Object> converted = new ArrayList<>(((Collection<?>) value).size());
            for (Object item : (Collection<?>) value) {
                converted.add(item == null ? null : converter.convert(item));
            }
            return converted;
        }
        if (value instanceof Object[]) {
            List<Object> converted = new ArrayList<>(((Object[]) value).length);
            for (Object item : (Object[]) value) {
                converted.add(item == null ? null : converter.convert(item));
            }
            return converted;
        }
        return value == null ? null : converter.convert(value);
    }

    static String typeOf(DataType type) {
        if (type == null) {
            return "STRING";
        }
        if (type instanceof BooleanType) {
            return "BOOLEAN";
        }
        if (type instanceof DateTimeType) {
            return "TIMESTAMP";
        }
        if (type instanceof LongType) {
            return "INT64";
        }
        if (type instanceof IntType) {
            return "INT32";
        }
        if (type instanceof FloatType) {
            return "FLOAT";
        }
        if (type instanceof DoubleType || type instanceof NumberType) {
            return "DOUBLE";
        }
        if (type instanceof ArrayType || type instanceof ObjectType || type instanceof GeoType) {
            return "STRING";
        }
        return "STRING";
    }

    static boolean isPropertyRows(AbstractDDLOperations.MetricType metricType, boolean rowMode) {
        return rowMode && metricType == AbstractDDLOperations.MetricType.properties;
    }

    /**
     * Logs and events can have several rows per thing in one millisecond; property rows of one thing and
     * property at the same time are the same point and may overwrite each other.
     */
    static boolean isSequenced(AbstractDDLOperations.MetricType metricType) {
        return metricType != AbstractDDLOperations.MetricType.properties;
    }

    static boolean isTimeColumn(String name) {
        return ThingsDataConstants.COLUMN_TIMESTAMP.equals(name) || "time".equalsIgnoreCase(name);
    }

    static long timestamp(Map<String, Object> row) {
        Object value = row.get("time");
        if (value == null) {
            value = row.get("_ts");
        }
        if (value == null) {
            value = row.get("timestamp");
        }
        if (value == null) {
            throw new IllegalArgumentException("IoTDB interval aggregation result did not include the time bucket");
        }
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof Date) {
            return ((Date) value).getTime();
        }
        return CastUtils.castDate(value).getTime();
    }
}
