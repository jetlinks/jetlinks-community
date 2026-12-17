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

import org.apache.iotdb.isession.pool.ISessionPool;
import org.apache.iotdb.isession.pool.SessionDataSetWrapper;
import org.apache.iotdb.session.pool.SessionPool;
import org.apache.tsfile.enums.TSDataType;
import org.apache.tsfile.read.common.Field;
import org.apache.tsfile.read.common.RowRecord;
import org.jetlinks.community.iotdb.utils.IoTDBSqlUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SynchronousSink;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public final class IoTDBTreeClientOperations implements IoTDBTreeOperations {

    // Tree databases are a single path level below root, e.g. root.jetlinks.
    private static final Pattern DATABASE_NODE = Pattern.compile("[A-Za-z0-9_]+");

    private final String databasePath;
    private final ISessionPool pool;
    private final long queryTimeoutInMs;
    private final int writeBatchSize;
    private final AtomicBoolean disposed = new AtomicBoolean();
    private volatile boolean databaseReady;

    public IoTDBTreeClientOperations(IoTDBProperties properties) {
        this(Objects.requireNonNull(properties, "properties").getDatabase(), createPool(properties),
             properties.getQueryTimeoutInMs(), properties.getWriteBatchSize());
    }

    public IoTDBTreeClientOperations(String database,
                                     ISessionPool pool,
                                     long queryTimeoutInMs,
                                     int writeBatchSize) {
        this.databasePath = databasePath(database);
        if (queryTimeoutInMs < 1 || writeBatchSize < 1) {
            throw new IllegalArgumentException("IoTDB timeout and write batch size must be positive");
        }
        this.pool = Objects.requireNonNull(pool, "pool");
        this.queryTimeoutInMs = queryTimeoutInMs;
        this.writeBatchSize = writeBatchSize;
    }

    static String databasePath(String database) {
        if (database == null || database.trim().isEmpty()) {
            throw new IllegalArgumentException("IoTDB database must not be empty");
        }
        String node = database.startsWith("root.") ? database.substring("root.".length()) : database;
        if (!DATABASE_NODE.matcher(node).matches()) {
            throw new IllegalArgumentException(
                "IoTDB Tree database must be a single node of letters, digits or underscores: " + database);
        }
        return "root." + node;
    }

    @Override
    public String getDatabasePath() {
        return databasePath;
    }

    @Override
    public Mono<Void> execute(String sql) {
        Objects.requireNonNull(sql, "sql");
        return Mono
            .<Void>fromRunnable(() -> {
                checkAlive();
                try {
                    pool.executeNonQueryStatement(sql);
                } catch (Throwable error) {
                    throw IoTDBValues.propagate("IoTDB operation failed", error);
                }
            })
            .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Flux<Map<String, Object>> query(String sql) {
        Objects.requireNonNull(sql, "sql");
        return Flux
            .using(
                () -> {
                    checkAlive();
                    return pool.executeQueryStatement(sql, queryTimeoutInMs);
                },
                this::rows,
                pool::closeResultSet)
            .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> ensureDatabase() {
        if (databaseReady) {
            return Mono.empty();
        }
        return databaseExists()
            .flatMap(exists -> exists
                ? Mono.empty()
                : execute("CREATE DATABASE " + databasePath)
                .onErrorResume(error -> databaseExists()
                    // Another node may have created it concurrently.
                    .flatMap(created -> created ? Mono.empty() : Mono.error(error))))
            .doOnSuccess(ignore -> databaseReady = true);
    }

    private Mono<Boolean> databaseExists() {
        return query("SHOW DATABASES " + databasePath).hasElements();
    }

    @Override
    public Mono<Void> write(Flux<IoTDBTreeRecord> records) {
        Objects.requireNonNull(records, "records");
        return ensureDatabase()
            .thenMany(records
                          .filter(record -> !record.isEmpty())
                          .buffer(writeBatchSize)
                          .concatMap(batch -> Mono
                              .fromRunnable(() -> writeBatch(batch))
                              .subscribeOn(Schedulers.boundedElastic()), 1))
            .then();
    }

    private void writeBatch(List<IoTDBTreeRecord> batch) {
        checkAlive();
        List<String> devices = new ArrayList<>(batch.size());
        List<Long> times = new ArrayList<>(batch.size());
        List<List<String>> measurements = new ArrayList<>(batch.size());
        List<List<TSDataType>> types = new ArrayList<>(batch.size());
        List<List<Object>> values = new ArrayList<>(batch.size());
        for (IoTDBTreeRecord record : batch) {
            List<String> rowMeasurements = new ArrayList<>(record.getMeasurements().size());
            List<TSDataType> rowTypes = new ArrayList<>(record.getMeasurements().size());
            List<Object> rowValues = new ArrayList<>(record.getMeasurements().size());
            for (int i = 0; i < record.getMeasurements().size(); i++) {
                TSDataType type = IoTDBValues.parseType(record.getTypes().get(i));
                rowMeasurements.add(IoTDBSqlUtils.quoteTreeNode(record.getMeasurements().get(i)));
                rowTypes.add(type);
                rowValues.add(IoTDBValues.convert(record.getValues().get(i), type));
            }
            devices.add(record.getDevice());
            times.add(record.getTimestamp());
            measurements.add(rowMeasurements);
            types.add(rowTypes);
            values.add(rowValues);
        }
        try {
            pool.insertAlignedRecords(devices, times, measurements, types, values);
        } catch (Throwable error) {
            throw IoTDBValues.propagate("Failed to insert IoTDB tree records", error);
        }
    }

    @Override
    public void dispose() {
        if (disposed.compareAndSet(false, true)) {
            pool.close();
        }
    }

    @Override
    public boolean isDisposed() {
        return disposed.get();
    }

    private void checkAlive() {
        if (disposed.get()) {
            throw new IllegalStateException("IoTDB operations have been disposed");
        }
    }

    private Flux<Map<String, Object>> rows(SessionDataSetWrapper dataSet) {
        List<String> columns = dataSet.getColumnNames();
        return Flux.generate(sink -> readNext(dataSet, columns, sink));
    }

    private static void readNext(SessionDataSetWrapper dataSet,
                                 List<String> columns,
                                 SynchronousSink<Map<String, Object>> sink) {
        try {
            if (!dataSet.hasNext()) {
                sink.complete();
                return;
            }
            sink.next(toMap(columns, dataSet.next()));
        } catch (Throwable error) {
            sink.error(IoTDBValues.propagate("Failed to read IoTDB query result", error));
        }
    }

    static Map<String, Object> toMap(List<String> columns, RowRecord row) {
        List<Field> fields = row.getFields();
        Map<String, Object> result = new LinkedHashMap<>(columns.size());
        int columnOffset = 0;
        if (columns.size() == fields.size() + 1 && "time".equalsIgnoreCase(columns.get(0))) {
            result.put("time", row.getTimestamp());
            columnOffset = 1;
        } else if (columns.size() != fields.size()) {
            throw new IllegalStateException("IoTDB result column count does not match its row values");
        }
        for (int index = 0; index < fields.size(); index++) {
            String column = IoTDBSqlUtils.unquoteTreeNode(columns.get(index + columnOffset));
            Field field = fields.get(index);
            result.put(column, field == null ? null : IoTDBValues.fieldValue(field));
        }
        return result;
    }

    private static ISessionPool createPool(IoTDBProperties properties) {
        if (properties.getNodeUrls() == null || properties.getNodeUrls().isEmpty()) {
            throw new IllegalArgumentException("At least one IoTDB node URL must be configured");
        }
        if (properties.getUsername() == null || properties.getUsername().trim().isEmpty()
            || properties.getPassword() == null || properties.getPassword().isEmpty()) {
            throw new IllegalArgumentException("IoTDB username and password must be configured");
        }
        if (properties.getMaxSize() < 1
            || properties.getConnectionTimeoutInMs() < 1
            || properties.getFetchSize() < 1
            || properties.getQueryTimeoutInMs() < 1
            || properties.getWriteBatchSize() < 1) {
            throw new IllegalArgumentException("IoTDB pool, timeout, fetch and batch sizes must be positive");
        }
        return new SessionPool.Builder()
            .nodeUrls(new ArrayList<>(properties.getNodeUrls()))
            .user(properties.getUsername())
            .password(properties.getPassword())
            .maxSize(properties.getMaxSize())
            .queryTimeoutInMs(properties.getQueryTimeoutInMs())
            .fetchSize(properties.getFetchSize())
            .connectionTimeoutInMs(properties.getConnectionTimeoutInMs())
            .build();
    }
}
