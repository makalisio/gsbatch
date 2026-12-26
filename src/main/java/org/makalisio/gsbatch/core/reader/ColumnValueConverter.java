/*
 * Copyright 2026 Makalisio Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.makalisio.gsbatch.core.reader;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.makalisio.gsbatch.core.exception.InvalidRecordException;
import org.makalisio.gsbatch.core.model.ColumnConfig;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Converts a raw extracted value (from JsonPath for REST, from XPath text for
 * SOAP, from the line tokenizer for CSV) into the type declared by {@link ColumnConfig#getType()}.
 *
 * <p>Shared by {@link RestGenericItemReader}, {@link SoapGenericItemReader} and
 * {@link CsvGenericItemReaderBuilder} (and by the SQL reader, for default values)
 * so that STRING/INTEGER/LONG/DECIMAL/DOUBLE/BOOLEAN/DATE/DATETIME conversion
 * (and the {@link DateTimeFormatter} cache backing DATE/DATETIME) is
 * implemented and tested in one place instead of two near-identical
 * switches.</p>
 *
 * <p>{@code value} may already be a typed {@link Number}/{@link Boolean}
 * (REST's JsonPath can return one directly) or a plain {@link String} (SOAP's
 * XPath always returns text) - both are handled. A {@code null} value returns
 * {@code null} without inspecting {@code column}; callers that treat a blank
 * string as "no value" (SOAP) must check that before calling {@link #convert}.</p>
 *
 * @author Makalisio
 * @since 0.0.1
 */
@Slf4j
public class ColumnValueConverter {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final Map<String, DateTimeFormatter> dateFormatters = new HashMap<>();

    /**
     * Converts {@code value} to the type declared by {@code column}.
     *
     * @param value  the raw extracted value, or {@code null}
     * @param column the column configuration (its {@code type} is assumed non-blank,
     *               enforced by {@code SourceConfig.validate()} for REST/SOAP sources)
     * @return the converted value, or the original {@code value} unchanged if the
     *         type is unrecognized
     * @throws InvalidRecordException if the value cannot be converted to the column type
     */
    public Object convert(Object value, ColumnConfig column) {
        return convert(value, column, false);
    }

    /**
     * Same as {@link #convert(Object, ColumnConfig)}, for text that may use a decimal comma.
     *
     * @param decimalComma {@code true} if DECIMAL and DOUBLE text uses a comma as decimal
     *                     separator. A dot is then rejected, never guessed: "1.234" may be
     *                     a thousands separator
     */
    Object convert(Object value, ColumnConfig column, boolean decimalComma) {
        if (value == null) {
            return null;
        }

        String type = column.getType().toUpperCase(Locale.ROOT);

        try {
            return switch (type) {
                case "STRING" -> convertToString(value, column);
                case "INTEGER", "LONG" -> convertToLong(value);
                case "DECIMAL" -> convertToBigDecimal(decimalComma ? withDecimalDot(value) : value);
                case "DOUBLE" -> convertToDouble(decimalComma ? withDecimalDot(value) : value);
                case "BOOLEAN" -> convertToBoolean(value);
                case "DATE" -> convertToDate(value, column.getFormat());
                case "DATETIME" -> convertToDateTime(value, column.getFormat());
                default -> value;
            };
        } catch (Exception e) {
            // Fail fast: handing the raw value downstream would let a malformed date or
            // number travel the pipeline as a String and be written (or rejected) far
            // from its cause. Spring Batch surfaces this as a read error (job failure,
            // or a skip when the step is fault tolerant).
            throw new InvalidRecordException(String.format(
                    "Cannot convert value '%s' to type %s for column '%s'%s: %s",
                    value, type, column.getName(),
                    column.getFormat() != null && !column.getFormat().isBlank()
                            ? " (format '" + column.getFormat() + "')" : "",
                    e.getMessage()), e);
        }
    }

    /**
     * Applies the column's {@code defaultValue} and {@code required} rules to a raw
     * extracted value, before any type conversion.
     *
     * <p>A value is "missing" when it is {@code null} or a blank string. A missing value
     * is replaced by {@link ColumnConfig#getDefaultValue()} when one is configured;
     * if it is still missing and the column is {@link ColumnConfig#isRequired() required},
     * the record is rejected.</p>
     *
     * @param value  the raw extracted value, possibly {@code null}
     * @param column the column configuration
     * @return the value to convert (possibly the default), or {@code null} if missing and optional
     * @throws InvalidRecordException if the column is required and no value or default is available
     */
    public Object applyMissingValueRules(Object value, ColumnConfig column) {
        boolean missing = value == null || (value instanceof String str && str.isBlank());
        if (!missing) {
            return value;
        }
        if (column.getDefaultValue() != null) {
            return column.getDefaultValue();
        }
        if (column.isRequired()) {
            throw new InvalidRecordException(
                    "Required column '" + column.getName() + "' is missing or empty and has no defaultValue");
        }
        return value == null ? null : value;
    }

    private Object convertToString(Object value, ColumnConfig column) {
        // Map/List from JSON must be serialized as valid JSON, not via toString()
        if (value instanceof Map || value instanceof List) {
            try {
                return OBJECT_MAPPER.writeValueAsString(value);
            } catch (Exception e) {
                log.warn("Failed to serialize JSON value for column {}: {}",
                        column.getName(), e.getMessage());
                return value.toString();
            }
        }
        return value.toString();
    }

    private Long convertToLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(trimmed(value));
    }

    /**
     * Exact decimal conversion, for amounts and prices. Numbers go through their text
     * form: {@code new BigDecimal(0.1d)} would expose the binary approximation
     * (0.1000000000000000055...) instead of 0.1.
     */
    private BigDecimal convertToBigDecimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        return new BigDecimal(trimmed(value));
    }

    private static String withDecimalDot(Object value) {
        String text = value.toString();
        if (text.indexOf('.') >= 0) {
            throw new IllegalArgumentException("unexpected '.', the decimal separator is ','");
        }
        return text.replace(',', '.');
    }

    private Double convertToDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return Double.parseDouble(trimmed(value));
    }

    private Boolean convertToBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        // Not Boolean.parseBoolean: it turns anything but "true" ("Y", "1", "oui") into false
        String text = trimmed(value);
        if ("true".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text)) {
            return false;
        }
        throw new IllegalArgumentException("expected 'true' or 'false'");
    }

    private LocalDate convertToDate(Object value, String format) {
        String dateStr = trimmed(value);
        return (format != null && !format.isBlank())
                ? LocalDate.parse(dateStr, formatterFor(format))
                : LocalDate.parse(dateStr);
    }

    private LocalDateTime convertToDateTime(Object value, String format) {
        String datetimeStr = trimmed(value);
        return (format != null && !format.isBlank())
                ? LocalDateTime.parse(datetimeStr, formatterFor(format))
                : LocalDateTime.parse(datetimeStr);
    }

    private String trimmed(Object value) {
        return value.toString().trim();
    }

    private DateTimeFormatter formatterFor(String pattern) {
        return dateFormatters.computeIfAbsent(pattern, DateTimeFormatter::ofPattern);
    }
}
