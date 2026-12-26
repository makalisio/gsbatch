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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class JdbcRejectHandlerTest {

    private EmbeddedDatabase database;

    @BeforeEach
    void createTable() {
        database = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true)
                .addScript("classpath:schema/gsbatch-reject.sql").build();
    }

    @AfterEach
    void shutdown() {
        database.shutdown();
    }

    private RejectedRecord reject(Long position, String message) {
        return new RejectedRecord("trades", 1, 2, RejectedRecord.Phase.WRITE, position, "SomeError", message,
                new GenericRecord(Map.of("iban", "SECRET")));
    }

    @Test
    void onReject_storesRejectWithTruncatedMessageAndUnknownPosition() {
        new JdbcRejectHandler(database).onReject(reject(null, "x".repeat(5000)));

        Map<String, Object> row = new JdbcTemplate(database).queryForMap("SELECT * FROM GSBATCH_REJECT");
        assertThat(row.get("SOURCE_NAME")).isEqualTo("trades");
        assertThat(row.get("PHASE")).isEqualTo("WRITE");
        assertThat(row.get("RECORD_POSITION")).isNull();
        assertThat((String) row.get("ERROR_MESSAGE")).hasSize(JdbcRejectHandler.MAX_MESSAGE_LENGTH);
        assertThat(row.values().toString()).doesNotContain("SECRET");
    }

    @Test
    void constructor_unsafeTableName_isRejected() {
        assertThatThrownBy(() -> new JdbcRejectHandler(database, "T; DROP TABLE X"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> new JdbcRejectHandler(database, "BATCH.MY_REJECTS")).doesNotThrowAnyException();
    }

    @Test
    void toString_leavesRecordContentOut() {
        assertThat(reject(3L, "bad").toString()).contains("position=3").doesNotContain("SECRET");
    }
}
