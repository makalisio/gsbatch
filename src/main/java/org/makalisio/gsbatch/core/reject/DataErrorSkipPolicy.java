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

import org.makalisio.gsbatch.core.exception.InvalidRecordException;
import org.springframework.batch.core.step.skip.SkipLimitExceededException;
import org.springframework.batch.core.step.skip.SkipPolicy;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;
import org.springframework.batch.infrastructure.item.validator.ValidationException;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;

/**
 * Skips records with invalid data, up to a limit. Any other error (HTTP call, database
 * down, wrong SQL or YAML, bug) is not the record's fault: it fails the job.
 *
 * @author Makalisio
 * @since 2.0.0
 */
public class DataErrorSkipPolicy implements SkipPolicy {

    // Oracle reports "value too large for column" with the catch-all SQLState 72000,
    // which Spring does not translate to a DataIntegrityViolationException
    private static final String ORACLE_SQL_STATE = "72000";
    private static final int ORACLE_VALUE_TOO_LARGE = 12899;

    private final int skipLimit;

    /**
     * @param skipLimit maximum number of skipped records
     */
    public DataErrorSkipPolicy(int skipLimit) {
        this.skipLimit = skipLimit;
    }

    @Override
    public boolean shouldSkip(Throwable error, long skipCount) {
        if (!isDataError(error)) {
            return false;
        }
        if (skipCount >= skipLimit) {
            throw new SkipLimitExceededException(skipLimit, error);
        }
        return true;
    }

    static boolean isDataError(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof InvalidRecordException
                    || t instanceof FlatFileParseException
                    || t instanceof ValidationException
                    || t instanceof DataIntegrityViolationException
                    || isOracleValueTooLarge(t)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOracleValueTooLarge(Throwable t) {
        return t instanceof SQLException sql
                && sql.getErrorCode() == ORACLE_VALUE_TOO_LARGE
                && ORACLE_SQL_STATE.equals(sql.getSQLState());
    }
}
