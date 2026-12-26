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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.makalisio.gsbatch.core.model.ColumnConfig;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.model.SourceConfig;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/** Reads a real H2 table through the SQL reader, with columns declared in the YAML. */
class SqlGenericItemReaderBuilderTest {

    @TempDir
    Path tempDir;

    private EmbeddedDatabase database;
    private JdbcCursorItemReader<GenericRecord> reader;

    @BeforeEach
    void createTable() {
        database = new EmbeddedDatabaseBuilder()
                .setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        JdbcTemplate jdbc = new JdbcTemplate(database);
        jdbc.execute("CREATE TABLE TRADES (id INT, amount DECIMAL(20,2), currency VARCHAR(3), note CLOB)");
        jdbc.update("INSERT INTO TRADES VALUES (1, 10.50, 'USD', 'long text'), (2, NULL, NULL, NULL)");
    }

    @AfterEach
    void close() {
        if (reader != null) {
            reader.close();
        }
        database.shutdown();
    }

    private ColumnConfig column(String name, String type, String defaultValue, boolean required) {
        ColumnConfig col = new ColumnConfig();
        col.setName(name);
        col.setType(type);
        col.setDefaultValue(defaultValue);
        col.setRequired(required);
        return col;
    }

    private JdbcCursorItemReader<GenericRecord> reader(ColumnConfig... columns) throws Exception {
        Files.writeString(tempDir.resolve("trades.sql"), "SELECT id, amount, currency, note FROM TRADES ORDER BY id");

        SourceConfig config = new SourceConfig();
        config.setName("trades");
        config.setType("SQL");
        config.setSqlDirectory(tempDir.toString());
        config.setSqlFile("trades.sql");
        config.setColumns(List.of(columns));

        reader = new SqlGenericItemReaderBuilder(
                new SqlFileLoader(), database, new DefaultListableBeanFactory()).build(config, Map.of());
        reader.open(new ExecutionContext());
        return reader;
    }

    @Test
    void read_declaredColumns_keepJdbcValuesAndNulls() throws Exception {
        reader(column("id", null, null, true), column("amount", "DECIMAL", null, false));

        GenericRecord first = reader.read();
        assertThat(first.get("id")).isEqualTo(1);
        assertThat(first.get("amount")).isEqualTo(new BigDecimal("10.50"));
        assertThat(reader.read().get("amount")).isNull();
        assertThat(reader.read()).isNull();
    }

    @Test
    void read_clob_isAStringNotALocator() throws Exception {
        reader(column("note", null, null, false));

        GenericRecord first = reader.read();
        reader.read();
        assertThat(first.get("note")).isEqualTo("long text");
    }

    @Test
    void read_columnAbsentFromQuery_failsWithSourceAndColumn() throws Exception {
        reader(column("id", null, null, false), column("amonut", "DECIMAL", "0", false));

        assertThatThrownBy(reader::read)
                .hasStackTraceContaining("Source 'trades'")
                .hasStackTraceContaining("'amonut'");
    }

    @Test
    void read_nullWithDefault_usesDefaultConvertedToColumnType() throws Exception {
        reader(column("amount", "DECIMAL", "0.00", true), column("currency", null, "EUR", false));

        assertThat(reader.read().getString("currency")).isEqualTo("USD");
        GenericRecord second = reader.read();
        assertThat(second.get("amount")).isEqualTo(new BigDecimal("0.00"));
        assertThat(second.get("currency")).isEqualTo("EUR");
    }

    @Test
    void read_nullRequiredWithoutDefault_failsWithSourceAndColumn() throws Exception {
        reader(column("amount", "DECIMAL", null, true));

        reader.read();
        assertThatThrownBy(reader::read)
                .hasStackTraceContaining("Source 'trades'")
                .hasStackTraceContaining("Required column 'amount'");
    }
}
