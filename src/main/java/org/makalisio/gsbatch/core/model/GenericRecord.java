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
package org.makalisio.gsbatch.core.model;

import org.makalisio.gsbatch.core.exception.InvalidRecordException;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Generic record that can hold dynamic key-value pairs.
 * Used as a flexible data structure for batch processing.
 *
 * @author Makalisio
 * @since 0.0.1
 */
public class GenericRecord {

    private final Map<String, Object> values = new HashMap<>();

    // Where the record comes from, to trace a reject. Not a field: absent from getValues()
    private Long sourcePosition;

    /**
     * Default constructor - creates an empty record.
     */
    public GenericRecord() {
    }

    /**
     * Constructor with initial values.
     *
     * @param initialValues map of field names to values
     */
    public GenericRecord(Map<String, Object> initialValues) {
        if (initialValues != null) {
            this.values.putAll(initialValues);
        }
    }

    /**
     * Puts a value in the record.
     *
     * @param name the field name
     * @param value the field value
     * @throws IllegalArgumentException if name is null or blank
     */
    public void put(String name, Object value) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Field name cannot be null or blank");
        }
        values.put(name, value);
    }

    /**
     * Gets a value from the record.
     *
     * @param name the field name
     * @return the field value, or null if not found
     */
    public Object get(String name) {
        return values.get(name);
    }

    /**
     * Gets a value as a String.
     *
     * @param name the field name
     * @return the value as String, or null if not found
     */
    public String getString(String name) {
        Object value = values.get(name);
        return value != null ? value.toString() : null;
    }

    /**
     * Gets a value as an Integer.
     *
     * @param name the field name
     * @return the value as Integer, or null if not found or blank
     * @throws InvalidRecordException if the value is present but is not a valid integer
     */
    public Integer getInteger(String name) {
        Object value = values.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof Integer) {
            return (Integer) value;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            // Exact: 3.00 is 3, but 1000.50 or an out-of-range value is an error
            return new BigDecimal(text).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw invalidNumber(name, value, "integer", e);
        }
    }

    /**
     * Gets a value as an Integer (alias for getInteger).
     *
     * @param name the field name
     * @return the value as Integer, or null if not found or blank
     * @throws InvalidRecordException if the value is present but is not a valid integer
     */
    public Integer getInt(String name) {
        return getInteger(name);
    }

    /**
     * Gets a value as a Long.
     *
     * @param name the field name
     * @return the value as Long, or null if not found or blank
     * @throws InvalidRecordException if the value is present but is not a valid long
     */
    public Long getLong(String name) {
        Object value = values.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof Long) {
            return (Long) value;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            // Exact: 3.00 is 3, but 1000.50 or an out-of-range value is an error
            return new BigDecimal(text).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw invalidNumber(name, value, "long", e);
        }
    }

    /**
     * Gets a value as a Double.
     *
     * @param name the field name
     * @return the value as Double, or null if not found or blank
     * @throws InvalidRecordException if the value is present but is not a valid double
     */
    public Double getDouble(String name) {
        Object value = values.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof Double) {
            return (Double) value;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException e) {
            throw invalidNumber(name, value, "double", e);
        }
    }

    /**
     * Gets a value as a BigDecimal. Use this accessor, not {@link #getDouble(String)},
     * for amounts and prices: it never loses precision.
     *
     * <p>As for the other numeric accessors, a value that is present but is not a
     * number is an error, not a {@code null}: an invalid amount must not be mistaken
     * for a missing one.</p>
     *
     * @param name the field name
     * @return the value as BigDecimal, or null if not found or blank
     * @throws InvalidRecordException if the value is present but is not a valid number
     */
    public BigDecimal getBigDecimal(String name) {
        Object value = values.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal) {
            return (BigDecimal) value;
        }
        String text = value.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException e) {
            throw invalidNumber(name, value, "decimal number", e);
        }
    }

    /**
     * @return 1-based position of the record in its source (physical line number for a CSV
     *         file, item or row number otherwise), or {@code null} if unknown
     */
    public Long getSourcePosition() {
        return sourcePosition;
    }

    /**
     * Set by the readers, and copied to the record returned by a processor.
     *
     * @param sourcePosition 1-based position, or {@code null}
     */
    public void setSourcePosition(Long sourcePosition) {
        this.sourcePosition = sourcePosition;
    }

    private static InvalidRecordException invalidNumber(String name, Object value, String expected,
                                                       RuntimeException cause) {
        return new InvalidRecordException(
                "Field '" + name + "' is not a valid " + expected + ": '" + value + "'", cause);
    }

    /**
     * Checks if the record contains a field.
     *
     * @param name the field name
     * @return true if the field exists
     */
    public boolean containsKey(String name) {
        return values.containsKey(name);
    }

    /**
     * Returns an unmodifiable view of the values map.
     *
     * @return unmodifiable map of field values
     */
    public Map<String, Object> getValues() {
        return Collections.unmodifiableMap(values);
    }

    /**
     * Returns the number of fields in the record.
     *
     * @return the number of fields
     */
    public int size() {
        return values.size();
    }

    /**
     * Checks if the record is empty.
     *
     * @return true if the record has no fields
     */
    public boolean isEmpty() {
        return values.isEmpty();
    }

    /**
     * Clears all fields from the record.
     */
    public void clear() {
        values.clear();
    }

    @Override
    public String toString() {
        return "GenericRecord" + values;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        GenericRecord that = (GenericRecord) o;
        return Objects.equals(values, that.values);
    }

    @Override
    public int hashCode() {
        return Objects.hash(values);
    }
}