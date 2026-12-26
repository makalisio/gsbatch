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

import lombok.extern.slf4j.Slf4j;

/**
 * Default {@link RejectHandler}: one WARN log per reject, without the record content.
 *
 * @author Makalisio
 * @since 2.0.0
 */
@Slf4j
public class LoggingRejectHandler implements RejectHandler {

    @Override
    public void onReject(RejectedRecord reject) {
        log.warn("Record rejected: {}", reject);
    }
}
