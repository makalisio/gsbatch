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

import org.makalisio.gsbatch.core.model.GenericRecord;

/**
 * A record skipped by the ingestion step.
 *
 * @param sourceName      source name
 * @param jobExecutionId  Spring Batch job execution id
 * @param stepExecutionId Spring Batch step execution id
 * @param phase           where the record was rejected
 * @param position        1-based position in the source (physical line number for a CSV file,
 *                        header included; item or row number otherwise), or {@code null} if unknown
 * @param errorType       simple class name of the error
 * @param message         reason; it may quote the invalid value
 * @param record          the record, or {@code null} in the READ phase. It may hold sensitive
 *                        data: the handlers provided by gsbatch never store nor log it
 * @author Makalisio
 * @since 3.0.0
 */
public record RejectedRecord(String sourceName, long jobExecutionId, long stepExecutionId, Phase phase,
                             Long position, String errorType, String message, GenericRecord record) {

    /** Step phase in which a record is rejected. */
    public enum Phase { READ, PROCESS, WRITE }

    /** Leaves the record content out, so that logging a reject does not leak it. */
    @Override
    public String toString() {
        return "RejectedRecord[source=" + sourceName + ", jobExecutionId=" + jobExecutionId
                + ", stepExecutionId=" + stepExecutionId + ", phase=" + phase + ", position=" + position
                + ", errorType=" + errorType + ", message=" + message + "]";
    }
}
