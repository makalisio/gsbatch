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

import org.makalisio.gsbatch.core.model.ExecutionType;
import org.makalisio.gsbatch.core.model.SourceConfig;
import org.makalisio.gsbatch.core.model.StepConfig;
import org.makalisio.gsbatch.core.model.WriterConfig;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.ResourceTransactionManager;

import javax.sql.DataSource;

/**
 * Runs writes to a secondary database in a transaction of that database.
 *
 * <p>The step transaction only covers the primary database. Without this, each statement sent
 * to another DataSource would be committed on its own, and a failing chunk would stay half
 * written.</p>
 *
 * <p>The secondary transaction commits <b>first</b>, then the step transaction with the
 * Spring Batch progress. This is not XA: if the second commit fails, the chunk is written
 * again on restart. That order is deliberate, since the opposite one would lose the chunk.
 * Writes to a secondary database should therefore be idempotent (e.g. {@code MERGE}).</p>
 *
 * @author Makalisio
 * @since 2.0.0
 */
public final class SecondaryTransaction {

    /** An action that may throw a checked exception. */
    @FunctionalInterface
    public interface Action {
        /**
         * @throws Exception to roll the transaction back
         */
        void run() throws Exception;
    }

    // null: the action already runs in the right transaction (the step's)
    private final PlatformTransactionManager transactionManager;

    private SecondaryTransaction(PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /**
     * For SQL executed by gsbatch on {@code dataSourceBean}.
     *
     * @param beans                  resolves the beans
     * @param dataSourceBean         DataSource bean name, or {@code null} for the primary one
     * @param transactionManagerBean transaction manager bean name, or {@code null}
     * @param primaryDataSource      primary DataSource, covered by the step transaction
     * @param location               where this is configured, for error messages
     * @return the transaction to run the SQL in
     * @throws IllegalStateException if a secondary DataSource has no matching transaction manager
     */
    public static SecondaryTransaction forSql(BeanFactory beans, String dataSourceBean,
                                              String transactionManagerBean, DataSource primaryDataSource,
                                              String location) {
        DataSource dataSource = isBlank(dataSourceBean)
                ? primaryDataSource : beans.getBean(dataSourceBean, DataSource.class);

        if (isBlank(transactionManagerBean)) {
            if (dataSource != primaryDataSource) {
                throw new IllegalStateException(String.format(
                        "%s.dataSourceBean '%s' is not the primary DataSource: its writes would not be "
                                + "transactional. Set %s.transactionManagerBean to the transaction manager of "
                                + "this DataSource", location, dataSourceBean, location));
            }
            return new SecondaryTransaction(null);
        }

        PlatformTransactionManager manager = beans.getBean(transactionManagerBean, PlatformTransactionManager.class);
        // Only JDBC transaction managers expose their DataSource (a JPA one exposes its
        // EntityManagerFactory): the others are trusted
        if (manager instanceof ResourceTransactionManager resourceManager
                && resourceManager.getResourceFactory() instanceof DataSource managed
                && unwrap(managed) != unwrap(dataSource)) {
            throw new IllegalStateException(String.format(
                    "%s.transactionManagerBean '%s' does not manage the DataSource used by %s (%s): its writes "
                            + "would not be transactional", location, transactionManagerBean, location,
                    isBlank(dataSourceBean) ? "primary" : "'" + dataSourceBean + "'"));
        }
        return new SecondaryTransaction(manager);
    }

    /**
     * For a Java bean, which chooses its DataSource itself.
     *
     * @param beans                  resolves the bean
     * @param transactionManagerBean transaction manager bean name, or {@code null} for the step transaction
     * @return the transaction to run the bean in
     */
    public static SecondaryTransaction forJava(BeanFactory beans, String transactionManagerBean) {
        return new SecondaryTransaction(isBlank(transactionManagerBean)
                ? null : beans.getBean(transactionManagerBean, PlatformTransactionManager.class));
    }

    /**
     * Checks every transaction of a source, so that a mistake is reported before the job
     * changes any data.
     *
     * @param config            source configuration
     * @param beans             resolves the beans
     * @param primaryDataSource primary DataSource
     * @throws IllegalStateException if a secondary DataSource has no matching transaction manager
     */
    public static void validate(SourceConfig config, BeanFactory beans, DataSource primaryDataSource) {
        forStep(config.getPreprocessing(), beans, primaryDataSource, "preprocessing");
        if (config.hasWriterConfig()) {
            forWriter(config.getWriter(), beans, primaryDataSource);
        }
        forStep(config.getPostprocessing(), beans, primaryDataSource, "postprocessing");
    }

    /**
     * @param writer            writer configuration
     * @param beans             resolves the beans
     * @param primaryDataSource primary DataSource
     * @return the transaction to write in
     */
    public static SecondaryTransaction forWriter(WriterConfig writer, BeanFactory beans, DataSource primaryDataSource) {
        return writer.getExecutionType() == ExecutionType.SQL
                ? forSql(beans, writer.getDataSourceBean(), writer.getTransactionManagerBean(), primaryDataSource, "writer")
                : forJava(beans, writer.getTransactionManagerBean());
    }

    /**
     * @param step              pre or post-processing configuration, possibly {@code null} or disabled
     * @param beans             resolves the beans
     * @param primaryDataSource primary DataSource
     * @param location          "preprocessing" or "postprocessing"
     * @return the transaction to run the step in
     */
    public static SecondaryTransaction forStep(StepConfig step, BeanFactory beans, DataSource primaryDataSource,
                                               String location) {
        if (step == null || !step.isEnabled()) {
            return new SecondaryTransaction(null);
        }
        return step.getExecutionType() == ExecutionType.SQL
                ? forSql(beans, step.getDataSourceBean(), step.getTransactionManagerBean(), primaryDataSource, location)
                : forJava(beans, step.getTransactionManagerBean());
    }

    /**
     * @return {@code false} if the step transaction is enough
     */
    public boolean isRequired() {
        return transactionManager != null;
    }

    /**
     * Runs the action, then commits; rolls back on any exception.
     *
     * @param action what to run
     * @throws Exception the exception of the action, unchanged
     */
    public void run(Action action) throws Exception {
        if (transactionManager == null) {
            action.run();
            return;
        }
        // Joins the step transaction if this is the same transaction manager
        TransactionStatus status = transactionManager.getTransaction(new DefaultTransactionDefinition());
        try {
            action.run();
        } catch (Throwable error) {
            try {
                transactionManager.rollback(status);
            } catch (RuntimeException | Error rollbackError) {
                error.addSuppressed(rollbackError);
            }
            throw error;
        }
        transactionManager.commit(status);
    }

    private static DataSource unwrap(DataSource dataSource) {
        return dataSource instanceof TransactionAwareDataSourceProxy proxy && proxy.getTargetDataSource() != null
                ? proxy.getTargetDataSource() : dataSource;
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}
