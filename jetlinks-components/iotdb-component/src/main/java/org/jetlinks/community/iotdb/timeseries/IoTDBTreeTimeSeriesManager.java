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

import org.jetlinks.core.metadata.PropertyMetadata;
import org.jetlinks.community.iotdb.IoTDBTreeOperations;
import org.jetlinks.community.things.data.ThingsDataConstants;
import org.jetlinks.community.timeseries.TimeSeriesManager;
import org.jetlinks.community.timeseries.TimeSeriesMetadata;
import org.jetlinks.community.timeseries.TimeSeriesMetric;
import org.jetlinks.community.timeseries.TimeSeriesService;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public class IoTDBTreeTimeSeriesManager implements TimeSeriesManager {

    private final IoTDBTreeOperations operations;
    private final ConcurrentMap<String, TimeSeriesService> services = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Map<String, String>> types = new ConcurrentHashMap<>();

    public IoTDBTreeTimeSeriesManager(IoTDBTreeOperations operations) {
        this.operations = operations;
    }

    @Override
    public TimeSeriesService getService(TimeSeriesMetric metric) {
        return getService(metric.getId());
    }

    @Override
    public TimeSeriesService getServices(TimeSeriesMetric... metrics) {
        if (metrics == null || metrics.length != 1) {
            throw new UnsupportedOperationException("IoTDB tree model supports one metric per service");
        }
        return getService(metrics[0]);
    }

    @Override
    public TimeSeriesService getServices(String... metrics) {
        if (metrics == null || metrics.length != 1) {
            throw new UnsupportedOperationException("IoTDB tree model supports one metric per service");
        }
        return getService(metrics[0]);
    }

    @Override
    public TimeSeriesService getService(String metric) {
        if (metric == null || metric.trim().isEmpty()) {
            throw new IllegalArgumentException("Metric must not be empty");
        }
        return services.computeIfAbsent(metric, key -> new IoTDBTreeTimeSeriesService(
            key, operations, () -> types.getOrDefault(key, Map.of())));
    }

    @Override
    public Mono<Void> registerMetadata(TimeSeriesMetadata metadata) {
        if (metadata == null || metadata.getMetric() == null) {
            return Mono.error(new IllegalArgumentException("Time-series metric metadata is required"));
        }
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put(ThingsDataConstants.COLUMN_ID, "STRING");
        for (PropertyMetadata property : metadata.getProperties()) {
            if (property == null || property.getId() == null || property.getId().isEmpty()) {
                continue;
            }
            if (ThingsDataConstants.COLUMN_TIMESTAMP.equalsIgnoreCase(property.getId())
                || "time".equalsIgnoreCase(property.getId())) {
                continue;
            }
            columns.putIfAbsent(property.getId(), IoTDBTimeSeriesManager.toIoTDBType(property.getValueType()));
        }
        // Measurements are created on first write with these types.
        return operations
            .ensureDatabase()
            .then(Mono.fromRunnable(() -> types.put(metadata.getMetric().getId(), Map.copyOf(columns))));
    }
}
