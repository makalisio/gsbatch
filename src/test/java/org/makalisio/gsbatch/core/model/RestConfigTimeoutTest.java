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
package org.makalisio.gsbatch.core.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class RestConfigTimeoutTest {

    private RestConfig config() {
        RestConfig config = new RestConfig();
        config.setUrl("https://api.example.com/orders");
        return config;
    }

    @Test
    void defaults_are30sConnectAnd60sRead() {
        RestConfig config = config();

        assertThat(config.getConnectionTimeout()).isEqualTo(30000);
        assertThat(config.getReadTimeout()).isEqualTo(60000);
        assertThatCode(config::validate).doesNotThrowAnyException();
    }

    @Test
    void validate_nonPositiveConnectionTimeout_fails() {
        RestConfig config = config();
        config.setConnectionTimeout(0);

        assertThatThrownBy(config::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rest.connectionTimeout");
    }

    @Test
    void validate_nonPositiveReadTimeout_fails() {
        RestConfig config = config();
        config.setReadTimeout(-1);

        assertThatThrownBy(config::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rest.readTimeout");
    }
}
