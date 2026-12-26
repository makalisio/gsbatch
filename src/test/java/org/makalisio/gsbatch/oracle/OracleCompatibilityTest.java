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
package org.makalisio.gsbatch.oracle;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.makalisio.gsbatch.core.model.ColumnConfig;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.model.SourceConfig;
import org.makalisio.gsbatch.core.model.WriterConfig;
import org.makalisio.gsbatch.core.reader.SqlFileLoader;
import org.makalisio.gsbatch.core.reader.SqlGenericItemReaderBuilder;
import org.makalisio.gsbatch.core.reject.DataErrorSkipPolicy;
import org.makalisio.gsbatch.core.reject.JdbcRejectHandler;
import org.makalisio.gsbatch.core.reject.RejectedRecord;
import org.makalisio.gsbatch.core.transaction.SecondaryTransaction;
import org.makalisio.gsbatch.core.writer.SqlGenericItemWriter;
import org.makalisio.gsbatch.core.writer.TransactionalItemWriter;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.item.database.JdbcCursorItemReader;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;

import javax.sql.DataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/**
 * What H2 cannot prove: the reject table script, the error codes and the types of a real Oracle
 * database. Runs in the {@code oracle} job of the CI, skipped without {@code GSBATCH_ORACLE_URL}.
 *
 * <p>To run it elsewhere, use an empty, disposable schema: the test creates its tables in it.</p>
 */
@EnabledIfEnvironmentVariable(named = "GSBATCH_ORACLE_URL", matches = ".+")
class OracleCompatibilityTest {

    private static final BigDecimal BIG_AMOUNT = new BigDecimal("12345678901234567.89");

    private static DataSource oracle;
    private static JdbcTemplate jdbc;

    @TempDir
    Path sqlDirectory;

    @BeforeAll
    static void createTables() {
        oracle = new DriverManagerDataSource(System.getenv("GSBATCH_ORACLE_URL"),
                System.getenv("GSBATCH_ORACLE_USER"), System.getenv("GSBATCH_ORACLE_PASSWORD"));
        jdbc = new JdbcTemplate(oracle);
        jdbc.execute("""
                CREATE TABLE TRADES (
                    trade_id   VARCHAR2(5 CHAR) PRIMARY KEY,
                    amount     NUMBER(20, 2) NOT NULL,
                    quantity   NUMBER(3),
                    trade_date DATE,
                    created_at TIMESTAMP)""");
        // The script shipped in the JAR, as a consumer would run it
        new ResourceDatabasePopulator(new ClassPathResource("schema/gsbatch-reject-oracle.sql")).execute(oracle);
    }

    @BeforeEach
    void emptyTables() {
        jdbc.update("DELETE FROM TRADES");
        jdbc.update("DELETE FROM GSBATCH_REJECT");
    }

    private static GenericRecord trade(String id, Object amount, Object quantity) {
        Map<String, Object> values = new HashMap<>();
        values.put("trade_id", id);
        values.put("amount", amount);
        values.put("quantity", quantity);
        values.put("trade_date", null);
        values.put("created_at", null);
        return new GenericRecord(values);
    }

    private ItemWriter<GenericRecord> writer(String sql) throws IOException {
        Files.writeString(sqlDirectory.resolve("write.sql"), sql);
        WriterConfig config = new WriterConfig();
        config.setSqlDirectory(sqlDirectory.toString());
        config.setSqlFile("write.sql");
        return new SqlGenericItemWriter(config, new SqlFileLoader(), oracle, "trades");
    }

    private ItemWriter<GenericRecord> insertWriter() throws IOException {
        return writer("INSERT INTO TRADES (trade_id, amount, quantity, trade_date, created_at)\n"
                + "VALUES (:trade_id, :amount, :quantity, :trade_date, :created_at)");
    }

    private JdbcCursorItemReader<GenericRecord> reader(String... columns) throws Exception {
        Files.writeString(sqlDirectory.resolve("read.sql"),
                "SELECT trade_id, amount, quantity, trade_date, created_at FROM TRADES\n"
                        + "WHERE amount >= :min_amount ORDER BY trade_id");
        SourceConfig config = new SourceConfig();
        config.setName("trades");
        config.setType("SQL");
        config.setSqlDirectory(sqlDirectory.toString());
        config.setSqlFile("read.sql");
        config.setColumns(java.util.Arrays.stream(columns).map(name -> {
            ColumnConfig column = new ColumnConfig();
            column.setName(name);
            return column;
        }).toList());
        JdbcCursorItemReader<GenericRecord> reader = new SqlGenericItemReaderBuilder(
                new SqlFileLoader(), oracle, new DefaultListableBeanFactory())
                .build(config, Map.of("min_amount", "0"));
        reader.open(new ExecutionContext());
        return reader;
    }

    // ── types ────────────────────────────────────────────────────────────────

    @Test
    void writeThenRead_keepsExactValuesDatesAndNulls() throws Exception {
        GenericRecord full = trade("T-1", BIG_AMOUNT, 42L);
        full.put("trade_date", LocalDate.of(2026, 1, 15));
        full.put("created_at", LocalDateTime.of(2026, 1, 15, 10, 30));

        insertWriter().write(Chunk.of(full, trade("T-2", new BigDecimal("0.10"), null)));

        JdbcCursorItemReader<GenericRecord> reader =
                reader("trade_id", "amount", "quantity", "trade_date", "created_at");
        try {
            GenericRecord first = reader.read();
            assertThat(first.getString("trade_id")).isEqualTo("T-1");
            assertThat(first.getBigDecimal("amount")).isEqualByComparingTo(BIG_AMOUNT);
            assertThat(first.getInteger("quantity")).isEqualTo(42);
            assertThat(first.get("trade_date")).isEqualTo(Timestamp.valueOf("2026-01-15 00:00:00"));
            assertThat(first.get("created_at")).as("a value usable without the Oracle driver classes")
                    .isEqualTo(Timestamp.valueOf("2026-01-15 10:30:00"));

            GenericRecord second = reader.read();
            assertThat(second.getBigDecimal("amount")).isEqualByComparingTo("0.10");
            assertThat(second.getInteger("quantity")).isNull();
            assertThat(reader.read()).isNull();
        } finally {
            reader.close();
        }
    }

    @Test
    void merge_canBeReplayed() throws Exception {
        ItemWriter<GenericRecord> merge = writer("""
                MERGE INTO TRADES t
                USING (SELECT :trade_id AS trade_id, :amount AS amount FROM dual) s
                ON (t.trade_id = s.trade_id)
                WHEN MATCHED THEN UPDATE SET t.amount = s.amount
                WHEN NOT MATCHED THEN INSERT (trade_id, amount) VALUES (s.trade_id, s.amount)""");
        Chunk<GenericRecord> chunk = Chunk.of(trade("T-1", BIG_AMOUNT, null), trade("T-2", BigDecimal.ONE, null));

        merge.write(chunk);
        merge.write(chunk);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TRADES", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT amount FROM TRADES WHERE trade_id = 'T-1'", BigDecimal.class))
                .isEqualByComparingTo(BIG_AMOUNT);
    }

    // ── errors: data or technical ────────────────────────────────────────────

    private boolean isSkipped(ItemWriter<GenericRecord> writer, GenericRecord record) {
        Throwable error = catchThrowable(() -> writer.write(Chunk.of(record)));
        assertThat(error).as("Oracle must reject %s", record.getValues()).isNotNull();
        return new DataErrorSkipPolicy(1).shouldSkip(error, 0);
    }

    @Test
    void dataErrors_areSkippable() throws Exception {
        ItemWriter<GenericRecord> insert = insertWriter();
        insert.write(Chunk.of(trade("T-1", BigDecimal.ONE, 1L)));

        assertThat(isSkipped(insert, trade("T-1", BigDecimal.ONE, 1L))).as("ORA-00001 duplicate key").isTrue();
        assertThat(isSkipped(insert, trade("T-2", null, 1L))).as("ORA-01400 NULL in a NOT NULL column").isTrue();
        assertThat(isSkipped(insert, trade("TOO-LONG", BigDecimal.ONE, 1L))).as("ORA-12899 text too long").isTrue();
        assertThat(isSkipped(insert, trade("T-3", BigDecimal.ONE, 1000L))).as("ORA-01438 number too large").isTrue();
        assertThat(isSkipped(insert, trade("T-4", "N/A", 1L))).as("ORA-01722 text in a number column").isTrue();
    }

    @Test
    void technicalErrors_areNotSkippable() throws Exception {
        assertThat(isSkipped(writer("INSERT INTO NO_SUCH_TABLE (id) VALUES (:trade_id)"),
                trade("T-1", BigDecimal.ONE, 1L))).as("ORA-00942 unknown table").isFalse();
        assertThat(isSkipped(writer("INSERT INTO TRADES (no_such_column) VALUES (:trade_id)"),
                trade("T-1", BigDecimal.ONE, 1L))).as("ORA-00904 unknown column").isFalse();
    }

    // ── transaction and rejects ──────────────────────────────────────────────

    @Test
    void secondaryTransaction_failingChunk_leavesNoRow() throws Exception {
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("oracleDs", oracle);
        beans.registerSingleton("oracleTm", new JdbcTransactionManager(oracle));
        SecondaryTransaction transaction = SecondaryTransaction.forSql(
                beans, "oracleDs", "oracleTm", new DriverManagerDataSource(), "writer");
        ItemWriter<GenericRecord> writer = new TransactionalItemWriter(insertWriter(), transaction);

        assertThatThrownBy(() -> writer.write(Chunk.of(
                trade("T-1", BigDecimal.ONE, 1L), trade("TOO-LONG", BigDecimal.ONE, 1L))))
                .isInstanceOf(Exception.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TRADES", Integer.class)).isZero();

        writer.write(Chunk.of(trade("T-1", BigDecimal.ONE, 1L)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM TRADES", Integer.class)).isEqualTo(1);
    }

    @Test
    void rejectTable_acceptsUnknownPositionAndLongAccentedMessage() {
        JdbcRejectHandler handler = new JdbcRejectHandler(oracle);

        handler.onReject(new RejectedRecord("trades", 1, 2, RejectedRecord.Phase.READ, 3L, "SomeError", "bad", null));
        // 4 bytes per character in the worst case, against the 4000 bytes of a VARCHAR2
        handler.onReject(new RejectedRecord("trades", 1, 2, RejectedRecord.Phase.WRITE, null, "SomeError",
                "é€".repeat(2000), null));

        List<Map<String, Object>> rejects = jdbc.queryForList("SELECT * FROM GSBATCH_REJECT ORDER BY REJECT_ID");
        assertThat(rejects).hasSize(2);
        assertThat(((Number) rejects.get(0).get("RECORD_POSITION")).intValue()).isEqualTo(3);
        assertThat(rejects.get(1).get("RECORD_POSITION")).isNull();
        assertThat((String) rejects.get(1).get("ERROR_MESSAGE")).hasSize(1000).startsWith("é€");
    }
}
