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
package org.makalisio.gsbatch.core.exception;

/**
 * One record holds invalid data (value of the wrong type, missing required value, ...).
 *
 * <p>With {@code writer.onError=SKIP}, this is what makes a record skippable: technical and
 * configuration errors are not. Custom processors and writers can throw it (or a subclass)
 * to reject a record. The message is traced with the reject: it should not hold more of the
 * record than needed.</p>
 *
 * @author Makalisio
 * @since 3.0.0
 */
public class InvalidRecordException extends IllegalStateException {

    private final Long position;

    /**
     * @param message why the record is invalid
     */
    public InvalidRecordException(String message) {
        this(message, null, null);
    }

    /**
     * @param message why the record is invalid
     * @param cause   the original error, or {@code null}
     */
    public InvalidRecordException(String message, Throwable cause) {
        this(message, cause, null);
    }

    /**
     * @param message  why the record is invalid
     * @param cause    the original error, or {@code null}
     * @param position 1-based position of the record in the source, or {@code null} if unknown
     */
    public InvalidRecordException(String message, Throwable cause, Long position) {
        super(message, cause);
        this.position = position;
    }

    /**
     * @return 1-based position of the record in the source, or {@code null} if unknown
     */
    public Long getPosition() {
        return position;
    }
}
