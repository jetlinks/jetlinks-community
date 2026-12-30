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

import org.apache.tsfile.enums.TSDataType;
import org.apache.tsfile.read.common.Field;
import org.jetlinks.community.utils.ObjectMappers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Value conversion shared by the Table and Tree model clients.
 */
final class IoTDBValues {

    static final Set<TSDataType> SUPPORTED_TYPES = Collections.unmodifiableSet(EnumSet.copyOf(Arrays.asList(
        TSDataType.BOOLEAN,
        TSDataType.INT32,
        TSDataType.INT64,
        TSDataType.FLOAT,
        TSDataType.DOUBLE,
        TSDataType.STRING,
        TSDataType.TEXT,
        TSDataType.TIMESTAMP,
        TSDataType.DATE,
        TSDataType.BLOB
    )));

    private IoTDBValues() {
    }

    static TSDataType parseType(String type) {
        if (type == null) {
            throw new IllegalArgumentException("IoTDB column type must not be empty");
        }
        TSDataType parsed;
        try {
            parsed = TSDataType.valueOf(type.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Unsupported IoTDB type: " + type, error);
        }
        if (!SUPPORTED_TYPES.contains(parsed)) {
            throw new IllegalArgumentException("Unsupported Apache IoTDB type: " + type);
        }
        return parsed;
    }

    static Object fieldValue(Field field) {
        TSDataType type = field.getDataType();
        if (type == null) {
            return null;
        }
        if (type == TSDataType.STRING || type == TSDataType.TEXT) {
            return field.getStringValue();
        }
        if (type == TSDataType.BLOB && field.getBinaryV() != null) {
            return field.getBinaryV().getValues();
        }
        return field.getObjectValue(type);
    }

    static Object convert(Object value, TSDataType type) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> || value instanceof Collection<?> || value.getClass().isArray()
            && !(value instanceof byte[])) {
            if (type == TSDataType.STRING || type == TSDataType.TEXT) {
                return ObjectMappers.toJsonString(value);
            }
            throw new IllegalArgumentException("Nested values require a STRING or TEXT IoTDB column");
        }
        switch (type) {
            case BOOLEAN:
                return value instanceof Boolean ? value : Boolean.parseBoolean(String.valueOf(value));
            case INT32:
                return number(value).intValue();
            case INT64:
                return number(value).longValue();
            case TIMESTAMP:
                return timestamp(value);
            case FLOAT:
                return number(value).floatValue();
            case DOUBLE:
                return number(value).doubleValue();
            case DATE:
                if (value instanceof LocalDate) {
                    return value;
                }
                if (value instanceof Date) {
                    return ((Date) value).toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
                }
                return LocalDate.parse(String.valueOf(value));
            case STRING:
            case TEXT:
                return scalarString(value);
            case BLOB:
                if (value instanceof byte[]) {
                    return value;
                }
                return scalarString(value).getBytes(StandardCharsets.UTF_8);
            default:
                throw new IllegalArgumentException("Unsupported Apache IoTDB value type: " + type);
        }
    }

    static String scalarString(Object value) {
        if (value instanceof Enum<?>) {
            return ((Enum<?>) value).name();
        }
        if (value instanceof Date) {
            return Instant.ofEpochMilli(((Date) value).getTime()).toString();
        }
        return String.valueOf(value);
    }

    static boolean isTimeColumn(String column) {
        return "time".equalsIgnoreCase(column)
            || "timestamp".equalsIgnoreCase(column)
            || "_ts".equalsIgnoreCase(column);
    }

    static RuntimeException propagate(String message, Throwable error) {
        if (error instanceof RuntimeException) {
            return (RuntimeException) error;
        }
        return new IllegalStateException(message, error);
    }

    private static Number number(Object value) {
        if (value instanceof Number) {
            return (Number) value;
        }
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("IoTDB numeric column received a non-numeric value", error);
        }
    }

    private static long timestamp(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof Date) {
            return ((Date) value).getTime();
        }
        if (value instanceof Instant) {
            return ((Instant) value).toEpochMilli();
        }
        if (value instanceof OffsetDateTime) {
            return ((OffsetDateTime) value).toInstant().toEpochMilli();
        }
        if (value instanceof ZonedDateTime) {
            return ((ZonedDateTime) value).toInstant().toEpochMilli();
        }
        if (value instanceof LocalDateTime) {
            return ((LocalDateTime) value).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        }
        return Long.parseLong(String.valueOf(value));
    }
}
