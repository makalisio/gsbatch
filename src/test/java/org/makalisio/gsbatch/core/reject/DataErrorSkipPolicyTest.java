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

import org.junit.jupiter.api.Test;
import org.makalisio.gsbatch.core.exception.InvalidRecordException;
import org.springframework.batch.core.step.skip.SkipLimitExceededException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.web.client.ResourceAccessException;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.*;

class DataErrorSkipPolicyTest {

    private final DataErrorSkipPolicy policy = new DataErrorSkipPolicy(2);

    @Test
    void shouldSkip_dataErrors_evenWrapped() {
        assertThat(policy.shouldSkip(new InvalidRecordException("bad"), 0)).isTrue();
        assertThat(policy.shouldSkip(new RuntimeException(new InvalidRecordException("bad")), 0)).isTrue();
        assertThat(policy.shouldSkip(new DuplicateKeyException("dup"), 1)).isTrue();
    }

    @Test
    void shouldSkip_technicalErrors_neverSkipped() {
        assertThat(policy.shouldSkip(new ResourceAccessException("timeout"), 0)).isFalse();
        assertThat(policy.shouldSkip(new DataAccessResourceFailureException("db down"), 0)).isFalse();
        assertThat(policy.shouldSkip(new NullPointerException(), 0)).isFalse();
    }

    @Test
    void shouldSkip_oracleErrors_onlyThoseCausedByTheData() {
        assertThat(policy.shouldSkip(oracle(12899), 0)).isTrue();
        assertThat(policy.shouldSkip(oracle(1722), 0)).isTrue();
        assertThat(policy.shouldSkip(oracle(1555), 0)).isFalse();
        // Same code, other database
        assertThat(policy.shouldSkip(new SQLException("Some MySQL error", "HY000", 1722), 0)).isFalse();
    }

    @Test
    void shouldSkip_limitReached_fails() {
        assertThatThrownBy(() -> policy.shouldSkip(new InvalidRecordException("bad"), 2))
                .isInstanceOf(SkipLimitExceededException.class);
        // Spring Batch probes with a negative count
        assertThat(policy.shouldSkip(new InvalidRecordException("bad"), -1)).isTrue();
    }

    private static UncategorizedSQLException oracle(int code) {
        return new UncategorizedSQLException("insert", null, new SQLException(String.format("ORA-%05d: error", code), "72000", code));
    }
}
