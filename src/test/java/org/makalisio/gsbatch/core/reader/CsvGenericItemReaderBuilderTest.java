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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.makalisio.gsbatch.core.model.ColumnConfig;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.model.SourceConfig;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.file.FlatFileItemReader;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class CsvGenericItemReaderBuilderTest {

    @TempDir
    Path tempDir;

    private ColumnConfig column(String name, String defaultValue, boolean required) {
        ColumnConfig col = new ColumnConfig();
        col.setName(name);
        col.setType("STRING");
        col.setDefaultValue(defaultValue);
        col.setRequired(required);
        return col;
    }

    private FlatFileItemReader<GenericRecord> reader(String csv, ColumnConfig... columns) throws IOException {
        return readerWithSeparator(null, csv, columns);
    }

    private FlatFileItemReader<GenericRecord> readerWithSeparator(String decimalSeparator, String csv,
                                                                  ColumnConfig... columns) throws IOException {
        Path file = tempDir.resolve("data.csv");
        Files.writeString(file, csv);

        SourceConfig config = new SourceConfig();
        config.setName("orders");
        config.setType("CSV");
        config.setPath(file.toString());
        config.setColumns(List.of(columns));
        config.setDecimalSeparator(decimalSeparator);
        config.validate();

        FlatFileItemReader<GenericRecord> reader = new CsvGenericItemReaderBuilder().build(config);
        reader.open(new ExecutionContext());
        return reader;
    }

    @Test
    void read_blankValueWithDefault_usesDefault() throws Exception {
        FlatFileItemReader<GenericRecord> reader = reader(
                "id;currency\n1;\n2;USD\n",
                column("id", null, false), column("currency", "EUR", false));

        assertThat(reader.read().getString("currency")).isEqualTo("EUR");
        assertThat(reader.read().getString("currency")).isEqualTo("USD");
    }

    @Test
    void read_blankRequiredValueWithoutDefault_fails() throws Exception {
        FlatFileItemReader<GenericRecord> reader = reader(
                "id;currency\n1;\n",
                column("id", null, false), column("currency", null, true));

        assertThatThrownBy(reader::read)
                .hasStackTraceContaining("Required column 'currency'");
    }

    @Test
    void read_optionalBlankValueWithoutDefault_isKeptAsBefore() throws Exception {
        FlatFileItemReader<GenericRecord> reader = reader(
                "id;currency\n1;\n",
                column("id", null, false), column("currency", null, false));

        assertThat(reader.read().getString("currency")).isEmpty();
    }

    // ── conversion to the declared type ──────────────────────────────────────

    private ColumnConfig typed(String name, String type, String format) {
        ColumnConfig col = column(name, null, false);
        col.setType(type);
        col.setFormat(format);
        return col;
    }

    @Test
    void read_typedColumns_areConverted() throws Exception {
        GenericRecord record = reader(
                "amount;qty;day\n12345678901234567.89;42;15/01/2024\n",
                typed("amount", "DECIMAL", null), typed("qty", "INTEGER", null),
                typed("day", "DATE", "dd/MM/yyyy")).read();

        assertThat(record.get("amount")).isEqualTo(new BigDecimal("12345678901234567.89"));
        assertThat(record.get("qty")).isEqualTo(42L);
        assertThat(record.get("day")).isEqualTo(LocalDate.of(2024, 1, 15));
    }

    @Test
    void read_invalidTypedValue_failsWithColumnAndValue() throws Exception {
        FlatFileItemReader<GenericRecord> reader = reader(
                "id;amount\n1;N/A\n", typed("id", "STRING", null), typed("amount", "DECIMAL", null));

        assertThatThrownBy(reader::read)
                .hasStackTraceContaining("'amount'")
                .hasStackTraceContaining("N/A");
    }

    @Test
    void read_blankOptionalTypedValue_isNull() throws Exception {
        GenericRecord record = reader(
                "id;amount\n1;\n", typed("id", "STRING", null), typed("amount", "DECIMAL", null)).read();

        assertThat(record.containsKey("amount")).isTrue();
        assertThat(record.get("amount")).isNull();
    }

    @Test
    void read_defaultValue_isConvertedToColumnType() throws Exception {
        ColumnConfig amount = column("amount", "0.00", false);
        amount.setType("DECIMAL");

        assertThat(reader("id;amount\n1;\n", typed("id", "STRING", null), amount).read().get("amount"))
                .isEqualTo(new BigDecimal("0.00"));
    }

    // ── decimalSeparator ─────────────────────────────────────────────────────

    @Test
    void read_decimalComma_isConvertedExactly() throws Exception {
        GenericRecord record = readerWithSeparator(",",
                "amount;rate;label\n-12345678901234567,89;1,5;a,b\n",
                typed("amount", "DECIMAL", null), typed("rate", "DOUBLE", null), typed("label", "STRING", null)).read();

        assertThat(record.get("amount")).isEqualTo(new BigDecimal("-12345678901234567.89"));
        assertThat(record.get("rate")).isEqualTo(1.5);
        assertThat(record.get("label")).isEqualTo("a,b");
    }

    @Test
    void read_dotWithDecimalComma_failsInsteadOfGuessing() throws Exception {
        // 1.234 could be 1234 (thousands separator) or 1.234
        FlatFileItemReader<GenericRecord> reader = readerWithSeparator(",",
                "id;amount\n1;1.234\n2;1.234,56\n", typed("id", "STRING", null), typed("amount", "DECIMAL", null));

        assertThatThrownBy(reader::read).hasStackTraceContaining("'1.234'");
        assertThatThrownBy(reader::read).hasStackTraceContaining("'1.234,56'");
    }

    @Test
    void read_commaWithoutDecimalSeparator_fails() throws Exception {
        FlatFileItemReader<GenericRecord> reader = reader(
                "id;amount\n1;1234,56\n", typed("id", "STRING", null), typed("amount", "DECIMAL", null));

        assertThatThrownBy(reader::read).hasStackTraceContaining("'1234,56'");
    }

    @Test
    void read_defaultValueWithDecimalComma_stillUsesDot() throws Exception {
        ColumnConfig amount = column("amount", "0.50", false);
        amount.setType("DECIMAL");

        assertThat(readerWithSeparator(",", "id;amount\n1;\n", typed("id", "STRING", null), amount)
                .read().get("amount")).isEqualTo(new BigDecimal("0.50"));
    }

    @Test
    void read_columnWithoutType_staysString() throws Exception {
        assertThat(reader("id\n007\n", typed("id", null, null)).read().get("id")).isEqualTo("007");
    }
}
