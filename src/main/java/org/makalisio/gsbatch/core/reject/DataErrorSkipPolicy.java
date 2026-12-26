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
import java.util.Set;

/**
 * Skips records with invalid data, up to a limit. Any other error (HTTP call, database
 * down, wrong SQL or YAML, bug) is not the record's fault: it fails the job.
 *
 * @author Makalisio
 * @since 2.0.0
 */
public class DataErrorSkipPolicy implements SkipPolicy {

    // Data errors that Spring does not translate to a DataIntegrityViolationException, since
    // Oracle reports them with a generic SQLState: text too long for its column (12899), and
    // text that is not a number (1722) or a date (1830 to 1861)
    private static final Set<Integer> ORACLE_DATA_ERRORS =
            Set.of(12899, 1722, 1830, 1839, 1840, 1841, 1843, 1847, 1858, 1861);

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
                    || isOracleDataError(t)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOracleDataError(Throwable t) {
        // The message is checked too: other databases use the same codes for other errors
        return t instanceof SQLException sql
                && ORACLE_DATA_ERRORS.contains(sql.getErrorCode())
                && sql.getMessage() != null
                && sql.getMessage().contains(String.format("ORA-%05d", sql.getErrorCode()));
    }
}
