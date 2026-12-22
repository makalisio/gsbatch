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
import java.nio.file.Files;
import java.nio.file.Path;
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
        Path file = tempDir.resolve("data.csv");
        Files.writeString(file, csv);

        SourceConfig config = new SourceConfig();
        config.setName("orders");
        config.setType("CSV");
        config.setPath(file.toString());
        config.setColumns(List.of(columns));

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
}
