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
package org.makalisio.gsbatch.core.reject;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * Stores rejects in a table, without the record content. Opt-in: declare it as a bean.
 *
 * <pre>
 * &#64;Bean
 * RejectHandler rejectHandler(DataSource dataSource) {
 *     return new JdbcRejectHandler(dataSource);
 * }
 * </pre>
 *
 * <p>Create the table first with {@code schema/gsbatch-reject-oracle.sql} or
 * {@code schema/gsbatch-reject.sql} (standard SQL), both in the gsbatch JAR.</p>
 *
 * <p>Use the DataSource of the step's transaction manager: rejects are then committed, or
 * rolled back, together with the chunk they belong to.</p>
 *
 * @author Makalisio
 * @since 2.0.0
 */
public class JdbcRejectHandler implements RejectHandler {

    /** Default table name. */
    public static final String DEFAULT_TABLE = "GSBATCH_REJECT";

    static final int MAX_MESSAGE_LENGTH = 1000;

    // The table name cannot be a bind variable: only accept a plain, optionally qualified name
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z][\\w$#]*(\\.[A-Za-z][\\w$#]*)?");

    private static final int[] TYPES = {Types.VARCHAR, Types.NUMERIC, Types.NUMERIC, Types.VARCHAR,
            Types.NUMERIC, Types.VARCHAR, Types.VARCHAR, Types.TIMESTAMP};

    private final JdbcTemplate jdbcTemplate;
    private final String insertSql;

    /**
     * @param dataSource DataSource holding the {@value #DEFAULT_TABLE} table
     */
    public JdbcRejectHandler(DataSource dataSource) {
        this(dataSource, DEFAULT_TABLE);
    }

    /**
     * @param dataSource DataSource holding the table
     * @param tableName  table name, optionally prefixed by its schema
     */
    public JdbcRejectHandler(DataSource dataSource, String tableName) {
        if (tableName == null || !TABLE_NAME.matcher(tableName).matches()) {
            throw new IllegalArgumentException("Invalid reject table name: '" + tableName + "'");
        }
        this.jdbcTemplate = new JdbcTemplate(dataSource);
        this.insertSql = "INSERT INTO " + tableName
                + " (SOURCE_NAME, JOB_EXECUTION_ID, STEP_EXECUTION_ID, PHASE, RECORD_POSITION,"
                + " ERROR_TYPE, ERROR_MESSAGE, REJECTED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    }

    @Override
    public void onReject(RejectedRecord reject) {
        jdbcTemplate.update(insertSql, new Object[]{
                reject.sourceName(), reject.jobExecutionId(), reject.stepExecutionId(), reject.phase().name(),
                reject.position(), reject.errorType(), truncate(reject.message()), Timestamp.from(Instant.now())
        }, TYPES);
    }

    private static String truncate(String message) {
        return message == null || message.length() <= MAX_MESSAGE_LENGTH
                ? message : message.substring(0, MAX_MESSAGE_LENGTH);
    }
}
