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

import org.hswebframework.web.api.crud.entity.PagerResult;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;
import org.jetlinks.community.Interval;
import org.jetlinks.community.iotdb.IoTDBModel;
import org.jetlinks.community.iotdb.IoTDBProperties;
import org.jetlinks.community.iotdb.IoTDBTreeClientOperations;
import org.jetlinks.community.iotdb.timeseries.IoTDBTreeTimeSeriesManager;
import org.jetlinks.community.things.data.PropertyAggregation;
import org.jetlinks.community.things.data.ThingsDataConstants;
import org.jetlinks.community.things.data.operations.AbstractDDLOperations;
import org.jetlinks.community.timeseries.TimeSeriesData;
import org.jetlinks.community.timeseries.TimeSeriesMetadata;
import org.jetlinks.community.timeseries.TimeSeriesMetric;
import org.jetlinks.community.timeseries.TimeSeriesService;
import org.jetlinks.community.timeseries.query.Aggregation;
import org.jetlinks.community.timeseries.query.AggregationData;
import org.jetlinks.community.timeseries.query.AggregationQueryParam;
import org.jetlinks.core.metadata.PropertyMetadata;
import org.jetlinks.core.metadata.SimplePropertyMetadata;
import org.jetlinks.core.metadata.types.DateTimeType;
import org.jetlinks.core.metadata.types.DoubleType;
import org.jetlinks.core.metadata.types.IntType;
import org.jetlinks.core.metadata.types.StringType;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs against a real IoTDB when IOTDB_TEST_ENDPOINT, IOTDB_TEST_USERNAME and IOTDB_TEST_PASSWORD are set.
 */
class IoTDBTreeNativeIntegrationTest {

    private static final long T0 = 1_700_000_000_000L;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    @Test
    void shouldStoreRowModePropertiesUnderThingAndPropertyPaths() {
        IoTDBTreeClientOperations operations = createOperations();
        try {
            IoTDBTreeThingDataHelper helper = new IoTDBTreeThingDataHelper(operations);
            String metric = "properties_tree-row";
            helper.registerMetric(AbstractDDLOperations.MetricType.properties, metric, List.of(
                SimplePropertyMetadata.of(ThingsDataConstants.COLUMN_ID, "ID", StringType.GLOBAL),
                SimplePropertyMetadata.of("deviceId", "Device", StringType.GLOBAL),
                SimplePropertyMetadata.of(ThingsDataConstants.COLUMN_PROPERTY_ID, "Property", StringType.GLOBAL),
                SimplePropertyMetadata.of(ThingsDataConstants.COLUMN_PROPERTY_NUMBER_VALUE, "Number", DoubleType.GLOBAL),
                SimplePropertyMetadata.of(ThingsDataConstants.COLUMN_PROPERTY_VALUE, "Value", StringType.GLOBAL),
                SimplePropertyMetadata.of(ThingsDataConstants.COLUMN_TIMESTAMP, "Timestamp", DateTimeType.GLOBAL)
            ), true, "deviceId").block(TIMEOUT);

            // Ids with dots, backticks and digits only must survive as single path nodes.
            String odd = "dev.1`x";
            helper.doSave(metric, Flux.just(
                property(T0, "r1", odd, "temperature", 20.5),
                property(T0, "r2", odd, "humidity", 42.0),
                property(T0 + 60_000, "r3", odd, "temperature", 23.5),
                property(T0 + 60_000, "r4", "1001", "temperature", 30.0)
            )).block(TIMEOUT);

            List<TimeSeriesData> all = helper.doQuery(metric, QueryParamEntity.of()).collectList().block(TIMEOUT);
            assertNotNull(all);
            assertEquals(4, all.size());
            assertEquals(T0 + 60_000, all.get(0).getTimestamp(), "rows are ordered by time descending");

            QueryParamEntity byThing = QueryParamEntity.newQuery()
                .where("deviceId", odd)
                .in(ThingsDataConstants.COLUMN_PROPERTY_ID, List.of("temperature"))
                .doPaging(0, 1)
                .getParam();
            PagerResult<TimeSeriesData> page = helper.doQueryPage(metric, byThing, data -> data).block(TIMEOUT);
            assertNotNull(page);
            assertEquals(2, page.getTotal());
            assertEquals(1, page.getData().size());
            TimeSeriesData latest = page.getData().get(0);
            assertEquals(odd, latest.getData().get("deviceId"));
            assertEquals("temperature", latest.getData().get(ThingsDataConstants.COLUMN_PROPERTY_ID));
            assertEquals(23.5d, number(latest.getData().get(ThingsDataConstants.COLUMN_PROPERTY_NUMBER_VALUE)));

            QueryParamEntity numericTerm = QueryParamEntity.newQuery()
                .where(ThingsDataConstants.COLUMN_PROPERTY_NUMBER_VALUE, "gte", 23)
                .getParam();
            assertEquals(3, helper.doQuery(metric, numericTerm).count().block(TIMEOUT));

            PropertyAggregation avg = new PropertyAggregation("temperature", "avgTemp", Aggregation.AVG, null);
            List<AggregationData> buckets = helper.aggregate(metric, QueryParamEntity.of(),
                                                             new Date(T0), new Date(T0 + 119_999),
                                                             Interval.ofMinutes(1), "HH:mm", 10,
                                                             new PropertyAggregation[]{avg}, true)
                .collectList().block(TIMEOUT);
            assertNotNull(buckets);
            // T0 is 20s into a minute, so the range covers three calendar minutes, newest first.
            assertEquals(3, buckets.size());
            assertTrue(buckets.get(0).get("avgTemp").isEmpty());
            // Buckets merge every thing at the metric level: (23.5 + 30.0) / 2 in the second minute.
            assertEquals(26.75d, number(buckets.get(1).get("avgTemp").orElseThrow()));
            assertEquals(20.5d, number(buckets.get(2).get("avgTemp").orElseThrow()));

            PropertyAggregation count = new PropertyAggregation("temperature", "total", Aggregation.COUNT, null);
            AggregationData total = helper.aggregate(metric, QueryParamEntity.newQuery().where("deviceId", odd).getParam(),
                                                     new Date(T0), new Date(T0 + 119_999), null, null, 1,
                                                     new PropertyAggregation[]{count}, true)
                .single().block(TIMEOUT);
            assertNotNull(total);
            assertEquals(2d, number(total.get("total").orElseThrow()));

            QueryParamEntity orTerm = QueryParamEntity.newQuery()
                .where("deviceId", odd).or("deviceId", "1001").getParam();
            assertThrows(UnsupportedOperationException.class, () -> helper.doQuery(metric, orTerm).blockLast(TIMEOUT));
        } finally {
            cleanUp(operations);
        }
    }

    @Test
    void shouldStoreColumnModePropertiesAndKeepLogRowsOfTheSameMillisecond() {
        IoTDBTreeClientOperations operations = createOperations();
        try {
            IoTDBTreeThingDataHelper helper = new IoTDBTreeThingDataHelper(operations);
            String metric = "properties_tree-column";
            helper.registerMetric(AbstractDDLOperations.MetricType.properties, metric, List.of(
                SimplePropertyMetadata.of(ThingsDataConstants.COLUMN_ID, "ID", StringType.GLOBAL),
                SimplePropertyMetadata.of("deviceId", "Device", StringType.GLOBAL),
                SimplePropertyMetadata.of("temperature", "Temperature", DoubleType.GLOBAL),
                SimplePropertyMetadata.of("battery", "Battery", IntType.GLOBAL)
            ), false, "deviceId").block(TIMEOUT);
            helper.doSave(metric, Flux.just(
                TimeSeriesData.of(T0, Map.of("id", "c1", "deviceId", "d1", "temperature", 21.0, "battery", 90)),
                TimeSeriesData.of(T0 + 1_000, Map.of("id", "c2", "deviceId", "d1", "temperature", 22.0)),
                TimeSeriesData.of(T0, Map.of("id", "c3", "deviceId", "d2", "temperature", 25.0, "battery", 70))
            )).block(TIMEOUT);

            List<TimeSeriesData> d1 = helper
                .doQuery(metric, QueryParamEntity.newQuery().where("deviceId", "d1").getParam())
                .collectList().block(TIMEOUT);
            assertNotNull(d1);
            assertEquals(2, d1.size());
            assertEquals("d1", d1.get(0).getData().get("deviceId"));
            assertEquals(90, d1.get(1).getData().get("battery"));

            PropertyAggregation max = new PropertyAggregation("temperature", "maxTemp", Aggregation.MAX, null);
            AggregationData maxTemp = helper.aggregate(metric, QueryParamEntity.of(), new Date(T0), new Date(T0 + 10_000),
                                                       null, null, 1, new PropertyAggregation[]{max}, false)
                .single().block(TIMEOUT);
            assertNotNull(maxTemp);
            assertEquals(25.0d, number(maxTemp.get("maxTemp").orElseThrow()));

            String logMetric = "device_log_tree";
            helper.registerMetric(AbstractDDLOperations.MetricType.log, logMetric, List.of(
                SimplePropertyMetadata.of(ThingsDataConstants.COLUMN_ID, "ID", StringType.GLOBAL),
                SimplePropertyMetadata.of("deviceId", "Device", StringType.GLOBAL),
                SimplePropertyMetadata.of(ThingsDataConstants.COLUMN_LOG_CONTENT, "Content", StringType.GLOBAL)
            ), true, "deviceId").block(TIMEOUT);
            helper.doSave(logMetric, Flux.just(
                TimeSeriesData.of(T0, Map.of("id", "l1", "deviceId", "d1", "content", "a")),
                TimeSeriesData.of(T0, Map.of("id", "l2", "deviceId", "d1", "content", "b"))
            )).block(TIMEOUT);
            PagerResult<TimeSeriesData> logs = helper
                .doQueryPage(logMetric, QueryParamEntity.newQuery().where("deviceId", "d1").getParam(), data -> data)
                .block(TIMEOUT);
            assertNotNull(logs);
            assertEquals(2, logs.getTotal(), "log rows of one thing in the same millisecond must both be kept");
            assertEquals("d1", logs.getData().get(0).getData().get("deviceId"));
        } finally {
            cleanUp(operations);
        }
    }

    @Test
    void shouldServeGenericTimeSeries() {
        IoTDBTreeClientOperations operations = createOperations();
        try {
            IoTDBTreeTimeSeriesManager manager = new IoTDBTreeTimeSeriesManager(operations);
            manager.registerMetadata(TimeSeriesMetadata.of(
                TimeSeriesMetric.of("device_metrics"),
                SimplePropertyMetadata.of("deviceId", "Device", StringType.GLOBAL),
                SimplePropertyMetadata.of("temperature", "Temperature", DoubleType.GLOBAL),
                SimplePropertyMetadata.of("status", "Status", StringType.GLOBAL))).block(TIMEOUT);
            TimeSeriesService service = manager.getService("device_metrics");
            service.save(Flux.just(
                TimeSeriesData.of(T0, Map.of("deviceId", "device-1", "temperature", 21.5, "status", "ready")),
                TimeSeriesData.of(T0, Map.of("deviceId", "device-2", "temperature", 25.0)),
                TimeSeriesData.of(T0 + 60_000, Map.of("deviceId", "device-1", "temperature", 24.0, "status", "warm"))
            )).block(TIMEOUT);

            List<TimeSeriesData> rows = service.query(QueryParamEntity.of()).collectList().block(TIMEOUT);
            assertNotNull(rows);
            assertEquals(3, rows.size(), "rows of the same millisecond must both be kept");
            assertFalse(rows.get(0).getData().containsKey("Device"));
            assertTrue(rows.stream().allMatch(row -> row.getData().get("id") != null));

            QueryParamEntity warm = QueryParamEntity.newQuery().where("temperature", "gte", 23).getParam();
            assertEquals(2, service.count(warm).block(TIMEOUT));

            AggregationData sum = service
                .aggregation(AggregationQueryParam.of().sum("temperature", "total").from(T0).to(T0 + 120_000))
                .single().block(TIMEOUT);
            assertNotNull(sum);
            assertEquals(70.5d, number(sum.get("total").orElseThrow()));

            // Value filters are aggregated per device and merged: 24.0 + 25.0 in two buckets.
            List<AggregationData> filtered = service
                .aggregation(AggregationQueryParam.of().sum("temperature", "total").avg("temperature", "avg")
                                 .filter(query -> query.where("temperature", "gte", 23))
                                 .from(T0).to(T0 + 120_000)
                                 .groupBy(Interval.ofMinutes(1), "window", "yyyy-MM-dd HH:mm"))
                .collectList().block(TIMEOUT);
            assertNotNull(filtered);
            assertEquals(2, filtered.size());
            assertEquals(24.0d, number(filtered.get(0).get("total").orElseThrow()));
            assertEquals(25.0d, number(filtered.get(1).get("avg").orElseThrow()));

            List<AggregationData> buckets = service
                .aggregation(AggregationQueryParam.of().sum("temperature", "total")
                                 .from(T0).to(T0 + 120_000)
                                 .groupBy(Interval.ofMinutes(1), "window", "yyyy-MM-dd HH:mm"))
                .collectList().block(TIMEOUT);
            assertNotNull(buckets);
            assertEquals(2, buckets.size(), "empty buckets are skipped");

            List<AggregationData> byDevice = service
                .aggregation(AggregationQueryParam.of().max("temperature", "max")
                                 .from(T0).to(T0 + 120_000)
                                 .groupBy("deviceId", "device"))
                .collectList().block(TIMEOUT);
            assertNotNull(byDevice);
            assertEquals(2, byDevice.size());
            assertEquals(24.0d, number(byDevice.stream()
                                           .filter(data -> "device-1".equals(data.get("device").orElse(null)))
                                           .findFirst().orElseThrow().get("max").orElseThrow()));
        } finally {
            cleanUp(operations);
        }
    }

    private static TimeSeriesData property(long timestamp, String id, String thing, String property, double value) {
        return TimeSeriesData.of(timestamp, Map.of(
            "id", id,
            "deviceId", thing,
            ThingsDataConstants.COLUMN_PROPERTY_ID, property,
            ThingsDataConstants.COLUMN_PROPERTY_NUMBER_VALUE, value,
            ThingsDataConstants.COLUMN_PROPERTY_VALUE, String.valueOf(value),
            ThingsDataConstants.COLUMN_TIMESTAMP, timestamp));
    }

    private static void cleanUp(IoTDBTreeClientOperations operations) {
        try {
            operations.execute("DELETE DATABASE " + operations.getDatabasePath()).block(TIMEOUT);
        } finally {
            operations.dispose();
        }
    }

    private static IoTDBTreeClientOperations createOperations() {
        String endpoint = System.getenv("IOTDB_TEST_ENDPOINT");
        String username = System.getenv("IOTDB_TEST_USERNAME");
        String password = System.getenv("IOTDB_TEST_PASSWORD");
        Assumptions.assumeTrue(endpoint != null && !endpoint.isBlank(), "IOTDB_TEST_ENDPOINT is not configured");
        Assumptions.assumeTrue(username != null && !username.isBlank(), "IOTDB_TEST_USERNAME is not configured");
        Assumptions.assumeTrue(password != null && !password.isBlank(), "IOTDB_TEST_PASSWORD is not configured");

        IoTDBProperties properties = new IoTDBProperties();
        properties.setModel(IoTDBModel.TREE);
        properties.setDatabase("db_eco_tree_" + UUID.randomUUID().toString().replace("-", ""));
        properties.setNodeUrls(List.of(endpoint));
        properties.setUsername(username);
        properties.setPassword(password);
        properties.setMaxSize(4);
        properties.setQueryTimeoutInMs(30_000);
        properties.setFetchSize(128);
        properties.setConnectionTimeoutInMs(5_000);
        properties.setWriteBatchSize(2);
        return new IoTDBTreeClientOperations(properties);
    }

    private static double number(Object value) {
        return ((Number) value).doubleValue();
    }
}
