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

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * Apache IoTDB Tree model client. Data is stored as aligned devices under {@link #getDatabasePath()}.
 */
public interface IoTDBTreeOperations extends Disposable {

    /**
     * @return the database path, such as {@code root.jetlinks}
     */
    String getDatabasePath();

    Mono<Void> execute(String sql);

    /**
     * Runs a Tree model query. The time column is returned as {@code time} in epoch milliseconds,
     * {@code ALIGN BY DEVICE} results keep the {@code Device} column and measurement names are unquoted.
     */
    Flux<Map<String, Object>> query(String sql);

    /**
     * Creates the configured database when it does not exist yet.
     */
    Mono<Void> ensureDatabase();

    Mono<Void> write(Flux<IoTDBTreeRecord> records);
}
