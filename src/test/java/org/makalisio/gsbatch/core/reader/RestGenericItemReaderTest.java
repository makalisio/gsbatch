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
package org.makalisio.gsbatch.core.reader;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.allOf;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.makalisio.gsbatch.core.exception.InvalidRecordException;
import org.makalisio.gsbatch.core.model.ColumnConfig;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.model.RestConfig;
import org.makalisio.gsbatch.core.model.SourceConfig;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/**
 * End-to-end tests for {@link RestGenericItemReader} driven through a real
 * {@link RestTemplate} bound to {@link MockRestServiceServer}, exercising the
 * full open()/read()/close() lifecycle instead of mocking HTTP.
 */
class RestGenericItemReaderTest {

    private RestTemplate restTemplate;
    private MockRestServiceServer server;

    private RestTemplate newRestTemplate() {
        RestTemplate template = new RestTemplate();
        server = MockRestServiceServer.createServer(template);
        return template;
    }

    private SourceConfig sourceConfig(String url) {
        SourceConfig config = new SourceConfig();
        config.setName("orders");
        config.setType("REST");

        RestConfig rest = new RestConfig();
        rest.setUrl(url);
        rest.setDataPath("$.data");
        config.setRest(rest);

        ColumnConfig id = new ColumnConfig();
        id.setName("id");
        id.setType("STRING");
        ColumnConfig amount = new ColumnConfig();
        amount.setName("amount");
        amount.setType("DECIMAL");
        config.setColumns(List.of(id, amount));

        return config;
    }

    private RestGenericItemReader reader(SourceConfig config, Map<String, Object> jobParameters) {
        restTemplate = newRestTemplate();
        RetryTemplate retryTemplate = new RetryTemplate();
        return new RestGenericItemReader(config, config.getRest(), jobParameters, restTemplate, retryTemplate);
    }

    private RestGenericItemReader reader(SourceConfig config, Map<String, Object> jobParameters,
                                          SimpleMeterRegistry meterRegistry) {
        restTemplate = newRestTemplate();
        RetryTemplate retryTemplate = new RetryTemplate();
        return new RestGenericItemReader(config, config.getRest(), jobParameters, restTemplate, retryTemplate, meterRegistry);
    }

    // ── NONE strategy ────────────────────────────────────────────────────────

    @Test
    void read_noneStrategy_returnsAllRecordsThenNull() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        RestGenericItemReader reader = reader(config, Map.of());

        server.expect(requestTo("https://api.example.com/orders"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        "{\"data\":[{\"id\":\"1\",\"amount\":10.5},{\"id\":\"2\",\"amount\":20}]}",
                        MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());

        GenericRecord first = reader.read();
        GenericRecord second = reader.read();
        GenericRecord third = reader.read();

        assertThat(first.getString("id")).isEqualTo("1");
        assertThat(first.getDouble("amount")).isEqualTo(10.5);
        assertThat(second.getString("id")).isEqualTo("2");
        assertThat(third).isNull();

        reader.close();
        server.verify();
    }

    @Test
    void read_decimalColumn_keepsExactJsonNumber() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        RestGenericItemReader reader = reader(config, Map.of());

        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess(
                        "{\"data\":[{\"id\":\"1\",\"amount\":12345678901234567.89},{\"id\":\"2\",\"amount\":10.50},"
                                + "{\"id\":\"3\",\"amount\":9007199254740993.5}]}",
                        MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());

        assertThat(reader.read().get("amount")).isEqualTo(new BigDecimal("12345678901234567.89"));
        assertThat(reader.read().get("amount")).isEqualTo(new BigDecimal("10.50"));
        // Short enough for json-smart to parse it as a (rounded) Double
        assertThat(reader.read().get("amount")).isEqualTo(new BigDecimal("9007199254740993.5"));

        reader.close();
        server.verify();
    }

    @Test
    void read_decimalColumnWithJsonPath_keepsExactJsonNumber() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        config.getColumns().get(1).setJsonPath("$.price.value");
        RestGenericItemReader reader = reader(config, Map.of());

        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess(
                        "{\"data\":[{\"id\":\"1\",\"price\":{\"value\":12345678901234567.89}}]}",
                        MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());

        assertThat(reader.read().get("amount")).isEqualTo(new BigDecimal("12345678901234567.89"));

        reader.close();
        server.verify();
    }

    // ── PAGE_SIZE strategy ───────────────────────────────────────────────────

    @Test
    void read_pageSizeStrategy_fetchesUntilEmptyPage() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        config.getRest().getPagination().setStrategy("PAGE_SIZE");
        config.getRest().getPagination().setPageSize(1);
        RestGenericItemReader reader = reader(config, Map.of());

        server.expect(requestTo(startsWith("https://api.example.com/orders?")))
                .andExpect(queryParam("page", "0"))
                .andExpect(queryParam("size", "1"))
                .andRespond(withSuccess("{\"data\":[{\"id\":\"1\",\"amount\":10}]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(startsWith("https://api.example.com/orders?")))
                .andExpect(queryParam("page", "1"))
                .andExpect(queryParam("size", "1"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());

        assertThat(reader.read().getString("id")).isEqualTo("1");
        assertThat(reader.read()).isNull();

        server.verify();
    }

    // ── bind variables in URL ────────────────────────────────────────────────

    @Test
    void open_resolvesBindVariablesInUrl() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders/:status");
        RestGenericItemReader reader = reader(config, Map.of("status", "NEW"));

        server.expect(requestTo("https://api.example.com/orders/NEW"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());
        assertThat(reader.read()).isNull();

        server.verify();
    }

    // ── POST body ─────────────────────────────────────────────────────────────

    @Test
    void fetchPage_postWithBody_sendsBodyAndDefaultsContentType() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        config.getRest().setMethod("POST");
        config.getRest().setBody("{\"status\":\":status\"}");
        RestGenericItemReader reader = reader(config, Map.of("status", "NEW"));

        server.expect(requestTo("https://api.example.com/orders"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().string("{\"status\":\"NEW\"}"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());
        assertThat(reader.read()).isNull();

        server.verify();
    }

    // ── error handling ────────────────────────────────────────────────────────

    @Test
    void read_truncatedJsonResponse_throwsInsteadOfSilentlyTruncating() throws Exception {
        // A truncated/broken response body must fail loudly - not be treated
        // as "0 items", which would be indistinguishable from a legitimate
        // last page and would silently truncate the ingestion.
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        RestGenericItemReader reader = reader(config, Map.of());

        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess("{\"data\":[", MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to extract items");
    }

    @Test
    void read_emptyResponseBody_returnsNullWithoutError() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        RestGenericItemReader reader = reader(config, Map.of());

        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess("", MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());

        assertThat(reader.read()).isNull();
    }

    // ── dataPath that does not match the response ─────────────────────────────

    private RestGenericItemReader openedReader(String response) {
        RestGenericItemReader reader = reader(sourceConfig("https://api.example.com/orders"), Map.of());
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        reader.open(new ExecutionContext());
        return reader;
    }

    @Test
    void read_dataPathMissingFromFirstPage_failsInsteadOfReadingNothing() {
        RestGenericItemReader reader = openedReader("{\"items\":[{\"id\":\"1\"}]}");

        assertThatThrownBy(reader::read)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'$.data'")
                .hasMessageContaining("path not found in the first response");
    }

    @Test
    void read_dataPathOnAScalar_fails() {
        RestGenericItemReader reader = openedReader("{\"data\":\"error\"}");

        assertThatThrownBy(reader::read)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("expected an array or an object, got String");
    }

    @Test
    void read_emptyOrNullData_endsWithoutError() throws Exception {
        assertThat(openedReader("{\"data\":[]}").read()).isNull();
        assertThat(openedReader("{\"data\":null}").read()).isNull();
    }

    @Test
    void read_dataPathMissingFromLaterPage_endsTheReading() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        config.getRest().getPagination().setStrategy("PAGE_SIZE");
        config.getRest().getPagination().setPageSize(1);
        RestGenericItemReader reader = reader(config, Map.of());
        server.expect(requestTo(startsWith("https://api.example.com/orders?")))
                .andExpect(queryParam("page", "0"))
                .andRespond(withSuccess("{\"data\":[{\"id\":\"1\"}]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(startsWith("https://api.example.com/orders?")))
                .andExpect(queryParam("page", "1"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        reader.open(new ExecutionContext());

        assertThat(reader.read().getString("id")).isEqualTo("1");
        assertThat(reader.read()).isNull();
        server.verify();
    }

    // ── close() ───────────────────────────────────────────────────────────────

    @Test
    void close_clearsBufferedRecords() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        RestGenericItemReader reader = reader(config, Map.of());

        // Both expectations registered upfront: MockRestServiceServer's default
        // expectation manager rejects new expectations once requests have started.
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess(
                        "{\"data\":[{\"id\":\"1\",\"amount\":1},{\"id\":\"2\",\"amount\":2}]}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess("{\"data\":[]}", MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());
        reader.read(); // consume one, leave one buffered
        reader.close();

        // Re-opening resets state; buffer from the previous execution must not leak in
        reader.open(new ExecutionContext());
        assertThat(reader.read()).isNull();
    }

    // ── metrics ──────────────────────────────────────────────────────────────

    @Test
    void read_noneStrategy_recordsItemAndCallMetrics() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RestGenericItemReader reader = reader(config, Map.of(), registry);

        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess(
                        "{\"data\":[{\"id\":\"1\",\"amount\":1},{\"id\":\"2\",\"amount\":2}]}",
                        MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());
        reader.read();
        reader.read();
        reader.read();
        reader.close();

        assertThat(registry.get("gsbatch.reader.items")
                .tag("source", "orders").tag("component", "rest-reader")
                .counter().count()).isEqualTo(2.0);
        assertThat(registry.get("gsbatch.reader.pages")
                .tag("source", "orders").tag("component", "rest-reader")
                .counter().count()).isEqualTo(1.0);
        assertThat(registry.get("gsbatch.reader.calls")
                .tag("source", "orders").tag("component", "rest-reader")
                .timer().count()).isEqualTo(1L);
    }

    @Test
    void read_truncatedJsonResponse_recordsErrorMetric() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RestGenericItemReader reader = reader(config, Map.of(), registry);

        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess("{\"data\":[", MediaType.APPLICATION_JSON));

        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read).isInstanceOf(IllegalStateException.class);

        assertThat(registry.get("gsbatch.errors")
                .tag("source", "orders").tag("component", "rest-reader")
                .tag("error", "json_extraction")
                .counter().count()).isEqualTo(1.0);
    }

    // ── Restart ──────────────────────────────────────────────────────────────

    private static final String THREE_ORDERS =
            "{\"data\":[{\"id\":\"1\"},{\"id\":\"2\"},{\"id\":\"3\"}]}";

    @Test
    void update_storesNumberOfItemsRead() throws Exception {
        RestGenericItemReader reader = reader(sourceConfig("https://api.example.com/orders"), Map.of());
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess(THREE_ORDERS, MediaType.APPLICATION_JSON));
        ExecutionContext context = new ExecutionContext();
        reader.open(context);

        reader.read();
        reader.read();
        reader.update(context);

        assertThat(context.getInt(RestGenericItemReader.ITEMS_READ_KEY)).isEqualTo(2);
    }

    @Test
    void open_afterRestart_skipsAlreadyCommittedItems() throws Exception {
        RestGenericItemReader reader = reader(sourceConfig("https://api.example.com/orders"), Map.of());
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess(THREE_ORDERS, MediaType.APPLICATION_JSON));
        ExecutionContext context = new ExecutionContext();
        context.putInt(RestGenericItemReader.ITEMS_READ_KEY, 2);

        reader.open(context);

        assertThat(reader.read().getString("id")).isEqualTo("3");
        assertThat(reader.read()).isNull();

        reader.update(context);
        assertThat(context.getInt(RestGenericItemReader.ITEMS_READ_KEY)).isEqualTo(3);
    }

    @Test
    void open_afterRestartWithMoreCommittedThanAvailable_endsCleanly() throws Exception {
        RestGenericItemReader reader = reader(sourceConfig("https://api.example.com/orders"), Map.of());
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess(THREE_ORDERS, MediaType.APPLICATION_JSON));
        ExecutionContext context = new ExecutionContext();
        context.putInt(RestGenericItemReader.ITEMS_READ_KEY, 10);

        reader.open(context);

        assertThat(reader.read()).isNull();
    }

    @Test
    void read_unconvertibleValue_failsInsteadOfPassingRawValueThrough() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        ColumnConfig amount = new ColumnConfig();
        amount.setName("amount");
        amount.setType("LONG");
        config.setColumns(List.of(amount));
        RestGenericItemReader reader = reader(config, Map.of());
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess("{\"data\":[{\"amount\":\"12,5 EUR\"}]}", MediaType.APPLICATION_JSON));
        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("12,5 EUR")
                .hasMessageContaining("'amount'");
    }

    @Test
    void read_invalidItems_areRejectedAloneWithoutFetchingThePageAgain() throws Exception {
        RestGenericItemReader reader = reader(sourceConfig("https://api.example.com/orders"), Map.of());
        // A single expected call: a second one would fail the test
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess("{\"data\":[{\"id\":\"1\",\"amount\":1},{\"id\":\"2\",\"amount\":\"N/A\"},"
                        + "null,{\"id\":\"4\",\"amount\":4}]}", MediaType.APPLICATION_JSON));
        ExecutionContext context = new ExecutionContext();
        reader.open(context);

        assertThat(reader.read().getSourcePosition()).isEqualTo(1L);
        assertThatThrownBy(reader::read)
                .isInstanceOfSatisfying(InvalidRecordException.class, e -> assertThat(e.getPosition()).isEqualTo(2L))
                .hasMessageContaining("N/A");
        assertThatThrownBy(reader::read).isInstanceOf(InvalidRecordException.class);
        assertThat(reader.read().getString("id")).isEqualTo("4");
        assertThat(reader.read()).isNull();

        // Rejected items are consumed: a restart must skip them too
        reader.update(context);
        assertThat(context.getInt(RestGenericItemReader.ITEMS_READ_KEY)).isEqualTo(4);
        server.verify();
    }

    @Test
    void open_afterRestart_skipsRejectedItemsWithoutConvertingThem() throws Exception {
        RestGenericItemReader reader = reader(sourceConfig("https://api.example.com/orders"), Map.of());
        server.expect(requestTo("https://api.example.com/orders"))
                .andRespond(withSuccess("{\"data\":[{\"id\":\"1\",\"amount\":\"N/A\"},{\"id\":\"2\",\"amount\":2}]}",
                        MediaType.APPLICATION_JSON));
        ExecutionContext context = new ExecutionContext();
        context.putInt(RestGenericItemReader.ITEMS_READ_KEY, 1);
        reader.open(context);

        assertThat(reader.read().getString("id")).isEqualTo("2");
    }

    // ── Encodage des query params ────────────────────────────────────────────

    private static final String ONE_ORDER = "{\"data\":[{\"id\":\"1\"}]}";

    @Test
    void read_queryParamWithPlus_isPercentEncodedNotSentAsSpace() throws Exception {
        // A base64 cursor such as "abc+def==" must keep its '+': a raw '+' is decoded as a space
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        config.getRest().setQueryParams(Map.of("cursor", "abc+def=="));
        RestGenericItemReader reader = reader(config, Map.of());
        server.expect(requestTo(allOf(containsString("cursor=abc%2Bdef%3D%3D"), not(containsString("+")))))
                .andRespond(withSuccess(ONE_ORDER, MediaType.APPLICATION_JSON));
        reader.open(new ExecutionContext());

        assertThat(reader.read().getString("id")).isEqualTo("1");
        server.verify();
    }

    @Test
    void read_queryParamWithAmpersand_cannotInjectExtraParameter() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        config.getRest().setQueryParams(Map.of("status", ":status"));
        RestGenericItemReader reader = reader(config, Map.of("status", "NEW&admin=true"));
        server.expect(requestTo(allOf(containsString("status=NEW%26admin%3Dtrue"), not(containsString("&admin")))))
                .andRespond(withSuccess(ONE_ORDER, MediaType.APPLICATION_JSON));
        reader.open(new ExecutionContext());

        assertThat(reader.read()).isNotNull();
        server.verify();
    }

    @Test
    void read_queryParamWithBraces_isNotTreatedAsTemplateVariable() throws Exception {
        SourceConfig config = sourceConfig("https://api.example.com/orders");
        config.getRest().setQueryParams(Map.of("filter", "{\"a\":1}"));
        RestGenericItemReader reader = reader(config, Map.of());
        server.expect(requestTo(containsString("filter=%7B%22a%22%3A1%7D")))
                .andRespond(withSuccess(ONE_ORDER, MediaType.APPLICATION_JSON));
        reader.open(new ExecutionContext());

        assertThat(reader.read()).isNotNull();
        server.verify();
    }
}
