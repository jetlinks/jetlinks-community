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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Numbers rows that share a timestamp: 0 for the first row of a millisecond, 1 for the second, and so on.
 * <p>
 * IoTDB keeps one row per device and timestamp, so rows of logs, events and generic time series that are
 * written in the same millisecond would overwrite each other. The sequence is stored as an extra TAG (Table
 * model) or path node (Tree model). Unlike a unique row id it stays bounded by the largest number of rows
 * written in one millisecond, so it does not create one IoTDB device per row.
 * <p>
 * Sequences are tracked per writer process for the most recent timestamps only; rows written by different
 * cluster nodes in the same millisecond, or long after the timestamp left the window, may still collide.
 */
public final class IoTDBRowSequencer {

    public static final String COLUMN = "_seq";

    private static final int DEFAULT_CAPACITY = 4096;

    private final Map<Long, int[]> recent;

    public IoTDBRowSequencer() {
        this(DEFAULT_CAPACITY);
    }

    public IoTDBRowSequencer(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("Sequencer capacity must be positive");
        }
        this.recent = new LinkedHashMap<>(Math.min(capacity, 256), 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, int[]> eldest) {
                return size() > capacity;
            }
        };
    }

    public synchronized String next(long timestamp) {
        int[] counter = recent.computeIfAbsent(timestamp, ignore -> new int[1]);
        return Integer.toString(counter[0]++);
    }
}
