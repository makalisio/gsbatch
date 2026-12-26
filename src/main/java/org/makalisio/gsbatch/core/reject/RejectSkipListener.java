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
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.springframework.batch.core.listener.SkipListener;
import org.springframework.batch.core.scope.context.StepContext;
import org.springframework.batch.core.scope.context.StepSynchronizationManager;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.infrastructure.item.file.FlatFileParseException;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Turns Spring Batch skips into {@link RejectedRecord}s for the {@link RejectHandler}.
 *
 * @author Makalisio
 * @since 3.0.0
 */
public class RejectSkipListener implements SkipListener<GenericRecord, GenericRecord> {

    private final String sourceName;
    private final RejectHandler handler;

    // When a write fails, Spring Batch replays the chunk item by item, in several transactions,
    // and notifies its read errors again after each one: remember those already handled.
    // Compared by identity, and bounded by skipLimit since one listener serves one step.
    private final Set<Throwable> handledReadErrors =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

    /**
     * @param sourceName source name
     * @param handler    receives the rejects
     */
    public RejectSkipListener(String sourceName, RejectHandler handler) {
        this.sourceName = sourceName;
        this.handler = handler;
    }

    @Override
    public void onSkipInRead(Throwable error) {
        if (!handledReadErrors.contains(error)) {
            reject(RejectedRecord.Phase.READ, null, error);
            handledReadErrors.add(error);
        }
    }

    @Override
    public void onSkipInProcess(GenericRecord item, Throwable error) {
        reject(RejectedRecord.Phase.PROCESS, item, error);
    }

    @Override
    public void onSkipInWrite(GenericRecord item, Throwable error) {
        reject(RejectedRecord.Phase.WRITE, item, error);
    }

    private void reject(RejectedRecord.Phase phase, GenericRecord item, Throwable error) {
        StepContext context = StepSynchronizationManager.getContext();
        if (context == null) {
            throw new IllegalStateException("No active step to attach a reject to, source: " + sourceName);
        }
        StepExecution step = context.getStepExecution();
        Throwable reason = reasonOf(error);
        handler.onReject(new RejectedRecord(sourceName, step.getJobExecutionId(), step.getId(), phase,
                item != null ? item.getSourcePosition() : positionOf(error),
                reason.getClass().getSimpleName(), reason.getMessage(), item));
    }

    /**
     * The most useful error of the chain. Never a {@link FlatFileParseException}, whose
     * message holds the whole line of the file.
     */
    static Throwable reasonOf(Throwable error) {
        Throwable last = error;
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof InvalidRecordException) {
                return t;
            }
            last = t;
        }
        return last instanceof FlatFileParseException
                ? new InvalidRecordException("The line cannot be parsed") : last;
    }

    static Long positionOf(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof FlatFileParseException parse) {
                return (long) parse.getLineNumber();
            }
            if (t instanceof InvalidRecordException invalid && invalid.getPosition() != null) {
                return invalid.getPosition();
            }
        }
        return null;
    }
}
