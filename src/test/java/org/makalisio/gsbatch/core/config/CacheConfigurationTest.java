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
package org.makalisio.gsbatch.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.cache.autoconfigure.CacheAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Non-regression: with Spring Boot's auto-configuration, enabling caching through
 * {@link CacheConfiguration} must yield a CacheManager. Since Boot 4 the cache
 * auto-configuration lives in spring-boot-starter-cache; without that dependency the
 * context of every consuming application failed with "No qualifying bean of type
 * CacheManager".
 */
class CacheConfigurationTest {

    @Test
    void cacheManagerIsAutoConfigured() {
        new ApplicationContextRunner()
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(CacheAutoConfiguration.class))
                .withUserConfiguration(CacheConfiguration.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(CacheManager.class);
                });
    }
}
