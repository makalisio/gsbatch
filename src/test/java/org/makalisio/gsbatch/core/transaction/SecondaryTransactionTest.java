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
package org.makalisio.gsbatch.core.transaction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.model.StepConfig;
import org.makalisio.gsbatch.core.model.WriterConfig;
import org.makalisio.gsbatch.core.reader.SqlFileLoader;
import org.makalisio.gsbatch.core.tasklet.GenericTasklet;
import org.makalisio.gsbatch.core.writer.SqlGenericItemWriter;
import org.makalisio.gsbatch.core.writer.TransactionalItemWriter;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Two real H2 databases; the step transaction is opened on the primary one. */
class SecondaryTransactionTest {

    @TempDir
    Path tempDir;

    private EmbeddedDatabase primary;
    private EmbeddedDatabase secondary;
    private StaticApplicationContext context;

    @BeforeEach
    void createDatabases() {
        primary = database();
        secondary = database();
        context = new StaticApplicationContext();
        context.getBeanFactory().registerSingleton("secondaryDs", secondary);
        context.getBeanFactory().registerSingleton("primaryTm", new JdbcTransactionManager(primary));
        context.getBeanFactory().registerSingleton("secondaryTm", new JdbcTransactionManager(secondary));
    }

    @AfterEach
    void shutdown() {
        primary.shutdown();
        secondary.shutdown();
    }

    private static EmbeddedDatabase database() {
        EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
                .setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        new JdbcTemplate(database).execute("CREATE TABLE T (id VARCHAR(3))");
        return database;
    }

    private int secondaryRows() {
        return new JdbcTemplate(secondary).queryForObject("SELECT COUNT(*) FROM T", Integer.class);
    }

    private SecondaryTransaction secondaryTransaction() {
        return SecondaryTransaction.forSql(context, "secondaryDs", "secondaryTm", primary, "writer");
    }

    @Test
    void write_failureInTheMiddleOfAChunk_leavesNoRow() throws Exception {
        Files.writeString(tempDir.resolve("insert.sql"), "INSERT INTO T (id) VALUES (:id)");
        WriterConfig config = new WriterConfig();
        config.setSqlDirectory(tempDir.toString());
        config.setSqlFile("insert.sql");
        SqlGenericItemWriter writer = new SqlGenericItemWriter(config, new SqlFileLoader(), secondary, "trades");
        Chunk<GenericRecord> chunk = Chunk.of(new GenericRecord(Map.of("id", "1")),
                new GenericRecord(Map.of("id", "too long")), new GenericRecord(Map.of("id", "3")));
        TransactionTemplate step = new TransactionTemplate(new JdbcTransactionManager(primary));

        // The bug: the step transaction does not cover the secondary database
        assertThatThrownBy(() -> step.executeWithoutResult(status -> writer.write(chunk)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(secondaryRows()).isPositive();
        new JdbcTemplate(secondary).update("DELETE FROM T");

        TransactionalItemWriter transactional = new TransactionalItemWriter(writer, secondaryTransaction());
        assertThatThrownBy(() -> step.executeWithoutResult(status -> {
            try {
                transactional.write(chunk);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        })).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(secondaryRows()).isZero();
    }

    @Test
    void tasklet_secondStatementFails_rollsBackTheFirst() throws Exception {
        Files.writeString(tempDir.resolve("post.sql"),
                "INSERT INTO T (id) VALUES ('1');\nINSERT INTO T (id) VALUES ('too long');");
        StepConfig config = new StepConfig();
        config.setEnabled(true);
        config.setType("SQL");
        config.setSqlDirectory(tempDir.toString());
        config.setSqlFile("post.sql");
        config.setDataSourceBean("secondaryDs");
        config.setTransactionManagerBean("secondaryTm");
        GenericTasklet tasklet = new GenericTasklet(
                config, Map.of(), new SqlFileLoader(), primary, context, "trades");

        assertThatThrownBy(() -> tasklet.execute(mock(StepContribution.class), mock(ChunkContext.class, RETURNS_DEEP_STUBS)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(secondaryRows()).isZero();
    }

    @Test
    void run_success_commits() throws Exception {
        secondaryTransaction().run(() -> new JdbcTemplate(secondary).update("INSERT INTO T VALUES ('1')"));

        assertThat(secondaryRows()).isEqualTo(1);
    }

    @Test
    void forSql_secondaryDataSourceWithoutTransactionManager_fails() {
        assertThatThrownBy(() -> SecondaryTransaction.forSql(context, "secondaryDs", null, primary, "writer"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("writer.transactionManagerBean")
                .hasMessageContaining("secondaryDs");
    }

    @Test
    void forSql_transactionManagerOfAnotherDatabase_fails() {
        assertThatThrownBy(() -> SecondaryTransaction.forSql(context, "secondaryDs", "primaryTm", primary, "writer"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not manage");
    }

    @Test
    void forSql_primaryDataSource_usesTheStepTransaction() {
        assertThat(SecondaryTransaction.forSql(context, null, null, primary, "writer").isRequired()).isFalse();
        assertThat(SecondaryTransaction.forSql(context, "secondaryDs", null, secondary, "writer").isRequired()).isFalse();
    }
}
