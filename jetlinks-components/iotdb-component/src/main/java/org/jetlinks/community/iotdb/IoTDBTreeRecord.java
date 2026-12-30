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
package org.jetlinks.community.iotdb;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * One aligned row of a Tree model device. Values are converted to the declared measurement types on write.
 */
public final class IoTDBTreeRecord {

    private final String device;
    private final long timestamp;
    private final List<String> measurements = new ArrayList<>();
    private final List<String> types = new ArrayList<>();
    private final List<Object> values = new ArrayList<>();

    /**
     * @param device    full device path with quoted nodes, such as {@code root.jetlinks.`metric`.`device-1`}
     * @param timestamp epoch milliseconds
     */
    public IoTDBTreeRecord(String device, long timestamp) {
        this.device = Objects.requireNonNull(device, "device");
        this.timestamp = timestamp;
    }

    /**
     * Adds a measurement. {@code null} values are skipped because aligned rows allow missing values.
     */
    public IoTDBTreeRecord add(String measurement, String type, Object value) {
        Objects.requireNonNull(measurement, "measurement");
        Objects.requireNonNull(type, "type");
        if (value != null) {
            measurements.add(measurement);
            types.add(type);
            values.add(value);
        }
        return this;
    }

    public String getDevice() {
        return device;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public List<String> getMeasurements() {
        return measurements;
    }

    public List<String> getTypes() {
        return types;
    }

    public List<Object> getValues() {
        return values;
    }

    public boolean isEmpty() {
        return measurements.isEmpty();
    }
}
