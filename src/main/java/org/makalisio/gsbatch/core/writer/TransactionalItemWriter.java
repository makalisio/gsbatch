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
package org.makalisio.gsbatch.core.writer;

import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.transaction.SecondaryTransaction;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;

/**
 * Writes each chunk in a transaction of the secondary database: all of it, or nothing.
 *
 * @author Makalisio
 * @since 2.0.0
 * @see SecondaryTransaction
 */
public class TransactionalItemWriter extends DelegatingItemStreamWriter {

    private final SecondaryTransaction transaction;

    /**
     * @param delegate    the actual writer
     * @param transaction transaction of the secondary database
     */
    public TransactionalItemWriter(ItemWriter<GenericRecord> delegate, SecondaryTransaction transaction) {
        super(delegate);
        this.transaction = transaction;
    }

    @Override
    public void write(Chunk<? extends GenericRecord> chunk) throws Exception {
        transaction.run(() -> super.write(chunk));
    }
}
