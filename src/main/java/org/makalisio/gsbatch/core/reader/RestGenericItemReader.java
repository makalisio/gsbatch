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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.Option;
import com.jayway.jsonpath.PathNotFoundException;
import com.jayway.jsonpath.spi.json.JacksonJsonProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.makalisio.gsbatch.core.metrics.GsbatchMetrics;
import org.makalisio.gsbatch.core.exception.InvalidRecordException;
import org.makalisio.gsbatch.core.model.ColumnConfig;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.model.RestConfig;
import org.makalisio.gsbatch.core.model.SourceConfig;
import org.makalisio.gsbatch.core.reader.pagination.PaginationHandler;
import org.makalisio.gsbatch.core.util.VariableResolver;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.springframework.http.*;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.*;

/**
 * REST API ItemReader with pagination, retry, and JSON extraction.
 *
 * <p>Features:</p>
 * <ul>
 *   <li>Paginated HTTP calls (PAGE_SIZE, OFFSET_LIMIT, CURSOR strategies)</li>
 *   <li>Bind variable resolution (:paramName from jobParameters)</li>
 *   <li>Environment variable resolution (${VAR})</li>
 *   <li>JsonPath extraction from nested JSON responses</li>
 *   <li>Automatic retry on transient HTTP errors (429, 503, 504)</li>
 *   <li>Authentication (API_KEY, BEARER)</li>
 * </ul>
 *
 * @author Makalisio
 * @since 0.0.1
 */
@Slf4j
public class RestGenericItemReader implements ItemStreamReader<GenericRecord> {

    private final SourceConfig sourceConfig;
    private final RestConfig restConfig;
    private final Map<String, Object> jobParameters;
    private final RestTemplate restTemplate;
    private final RetryTemplate retryTemplate;
    private final Configuration jsonPathConfig;

    // Pagination state - delegated to a strategy-specific handler, built in open()
    private PaginationHandler paginationHandler;
    private Integer totalItems = null;
    private int itemsRead = 0;
    private boolean firstPage = true;

    /**
     * ExecutionContext key holding how many items were handed to the step. Persisted on
     * every chunk commit so a restarted execution resumes after the committed items
     * instead of re-ingesting them.
     */
    static final String ITEMS_READ_KEY = "gsbatch.reader.itemsRead";

    // Items already committed by a previous execution, to be skipped on restart
    private int itemsToSkip = 0;

    // Raw JSON items of the current page, converted one by one in read() so that an invalid
    // item is rejected alone, without failing nor re-fetching its page
    private Queue<Object> buffer = new LinkedList<>();

    // Resolved values (computed once in open())
    private String resolvedUrl;
    private Map<String, String> resolvedQueryParams;
    private HttpHeaders resolvedHeaders;
    private String resolvedBody;

    private final ColumnValueConverter columnValueConverter = new ColumnValueConverter();
    private final GsbatchMetrics metrics;

    /**
     * @param sourceConfig    source configuration from YAML
     * @param restConfig      REST-specific configuration
     * @param jobParameters   job parameters for bind variable resolution
     * @param restTemplate    configured RestTemplate with auth interceptor
     * @param retryTemplate   configured RetryTemplate for transient errors
     */
    public RestGenericItemReader(SourceConfig sourceConfig,
                                 RestConfig restConfig,
                                 Map<String, Object> jobParameters,
                                 RestTemplate restTemplate,
                                 RetryTemplate retryTemplate) {
        this(sourceConfig, restConfig, jobParameters, restTemplate, retryTemplate, new SimpleMeterRegistry());
    }

    /**
     * @param sourceConfig    source configuration from YAML
     * @param restConfig      REST-specific configuration
     * @param jobParameters   job parameters for bind variable resolution
     * @param restTemplate    configured RestTemplate with auth interceptor
     * @param retryTemplate   configured RetryTemplate for transient errors
     * @param meterRegistry   registry metrics are published to (see {@link GsbatchMetrics})
     */
    public RestGenericItemReader(SourceConfig sourceConfig,
                                 RestConfig restConfig,
                                 Map<String, Object> jobParameters,
                                 RestTemplate restTemplate,
                                 RetryTemplate retryTemplate,
                                 MeterRegistry meterRegistry) {
        this.sourceConfig = sourceConfig;
        this.restConfig = restConfig;
        this.jobParameters = Collections.unmodifiableMap(jobParameters);
        this.restTemplate = restTemplate;
        this.retryTemplate = retryTemplate;
        this.metrics = new GsbatchMetrics(meterRegistry, sourceConfig.getName(), "rest-reader");

        // JsonPath configuration: suppress exceptions, return null for missing paths.
        // JSON decimals are parsed as BigDecimal: the default provider (json-smart) turns
        // decimals of up to 18 characters into Double, which rounds some of them
        // (9007199254740993.5) and drops the scale (10.50) before the column type is read.
        this.jsonPathConfig = Configuration.builder()
                .jsonProvider(new JacksonJsonProvider(new ObjectMapper()
                        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)))
                .options(Option.SUPPRESS_EXCEPTIONS, Option.DEFAULT_PATH_LEAF_TO_NULL)
                .build();

        log.info("RestGenericItemReader initialized for source '{}'", sourceConfig.getName());
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  ItemStreamReader implementation
    // ─────────────────────────────────────────────────────────────────────────

    @Override
    public void open(org.springframework.batch.infrastructure.item.ExecutionContext executionContext) {
        log.info("Opening REST reader for source '{}'", sourceConfig.getName());

        // Resolve URL, query params, headers, and body once
        resolvedUrl = resolveVariables(restConfig.getUrl(), "rest.url");
        resolvedQueryParams = resolveQueryParams();
        resolvedHeaders = buildHeaders();
        resolvedBody = resolveVariables(restConfig.getBody(), "rest.body");

        // Fresh pagination state for this execution
        paginationHandler = PaginationHandler.forStrategy(restConfig, jsonPathConfig);
        itemsRead = 0;
        firstPage = true;
        buffer.clear();

        // Restart: a previous execution already committed this many items. Pages are
        // re-fetched from the start and the committed items skipped, which works for
        // every pagination strategy (cursors included) without persisting its state.
        itemsToSkip = executionContext.containsKey(ITEMS_READ_KEY)
                ? executionContext.getInt(ITEMS_READ_KEY) : 0;
        if (itemsToSkip > 0) {
            log.info("REST reader restarting for source '{}' - skipping {} already committed item(s)",
                    sourceConfig.getName(), itemsToSkip);
        }

        log.info("REST reader opened - URL: {}, pagination: {}",
                resolvedUrl, restConfig.getPagination().getStrategy());
    }

    @Override
    public GenericRecord read() throws Exception {
        skipCommittedItems();

        if (!hasNext()) {
            return null;
        }
        Object item = buffer.poll();
        // Counted before the conversion: a rejected item is consumed too, so a restart
        // must skip it like the others
        itemsRead++;
        GenericRecord record;
        try {
            record = convertJsonToRecord(item);
        } catch (InvalidRecordException e) {
            metrics.error("invalid_record");
            throw new InvalidRecordException(e.getMessage(), e, (long) itemsRead);
        }
        record.setSourcePosition((long) itemsRead);
        metrics.itemsRead(1);
        return record;
    }

    @Override
    public void update(org.springframework.batch.infrastructure.item.ExecutionContext executionContext) {
        executionContext.putInt(ITEMS_READ_KEY, itemsRead);
    }

    /**
     * Whether an item is buffered, fetching pages while the buffer is empty and more may exist.
     * A page can legitimately come back empty (e.g. a filtered CURSOR page) while still
     * carrying a valid next cursor, so a single fetch attempt is not enough to decide
     * there is no more data.
     */
    private boolean hasNext() throws Exception {
        while (buffer.isEmpty() && !paginationHandler.isDone()) {
            fetchNextPage();
        }
        return !buffer.isEmpty();
    }

    private void skipCommittedItems() throws Exception {
        while (itemsToSkip > 0) {
            if (!hasNext()) {
                log.warn("Source '{}' - API returned fewer items than the {} already committed " +
                        "by the previous execution; {} item(s) could not be skipped",
                        sourceConfig.getName(), itemsRead + itemsToSkip, itemsToSkip);
                itemsToSkip = 0;
                return;
            }
            buffer.poll();
            itemsRead++;
            itemsToSkip--;
        }
    }

    @Override
    public void close() {
        log.info("Closing REST reader for source '{}' - total items read: {}",
                sourceConfig.getName(), itemsRead);
        buffer.clear();
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Pagination
    // ─────────────────────────────────────────────────────────────────────────

    private void fetchNextPage() throws Exception {
        Map<String, String> pageParams = new HashMap<>(resolvedQueryParams);
        pageParams.putAll(paginationHandler.nextPageParams());

        fetchPage(buildUrl(resolvedUrl, pageParams));
    }

    private void fetchPage(URI url) throws Exception {
        log.debug("Fetching page: {}", url);

        // Execute HTTP request with retry, timing the full call (including any retries)
        String jsonResponse;
        try {
            jsonResponse = metrics.recordCall(() -> retryTemplate.execute(context -> {
                ResponseEntity<String> response = restTemplate.exchange(
                        url, HttpMethod.valueOf(restConfig.getMethod()),
                        buildRequestEntity(), String.class
                );

                if (!response.getStatusCode().is2xxSuccessful()) {
                    throw new IllegalStateException(
                            "HTTP request failed with status: " + response.getStatusCode());
                }

                return response.getBody();
            }));
        } catch (Exception e) {
            metrics.error("http_call");
            throw e;
        }

        metrics.pageFetched();

        if (jsonResponse == null || jsonResponse.isBlank()) {
            log.warn("Empty response from API");
            paginationHandler.onPageFetched(Collections.emptyList(), jsonResponse);
            return;
        }

        // Extract total count if configured (for logging progress)
        if (totalItems == null && restConfig.getPagination().getTotalPath() != null) {
            try {
                Object totalObj = JsonPath.using(jsonPathConfig)
                        .parse(jsonResponse)
                        .read(restConfig.getPagination().getTotalPath());
                if (totalObj instanceof Number) {
                    totalItems = ((Number) totalObj).intValue();
                    log.info("Total items to fetch: {}", totalItems);
                }
            } catch (Exception e) {
                log.warn("Could not extract total count from response", e);
            }
        }

        // Extract items array from JSON
        List<?> jsonItems = extractItems(jsonResponse);
        firstPage = false;
        log.debug("Extracted {} items from JSON", jsonItems.size());

        buffer.addAll(jsonItems);
        paginationHandler.onPageFetched(jsonItems, jsonResponse);
    }

    private List<?> extractItems(String jsonResponse) {
        try {
            Object extracted = JsonPath.using(jsonPathConfig)
                    .parse(jsonResponse)
                    .read(restConfig.getDataPath());

            if (extracted == null) {
                // On the first page, a path that does not exist is a wrong dataPath or an error
                // body sent with a 200: ending here would report a successful run with no data.
                // An explicit null, or a path missing from a later page, still means "no items".
                if (firstPage && !dataPathExists(jsonResponse)) {
                    throw new IllegalStateException("path not found in the first response");
                }
                log.warn("JsonPath '{}' returned null", restConfig.getDataPath());
                return Collections.emptyList();
            }

            if (extracted instanceof List) {
                return (List<?>) extracted;
            } else if (extracted instanceof Map) {
                // Single item wrapped in object - wrap it in a list
                return List.of(extracted);
            } else {
                throw new IllegalStateException("expected an array or an object, got "
                        + extracted.getClass().getSimpleName());
            }
        } catch (Exception e) {
            // A failure here means the response body is broken (invalid JSON) or does not
            // match dataPath - not that pagination is exhausted.
            // Returning an empty list would be indistinguishable from a legitimate
            // last page and would silently truncate the ingestion.
            metrics.error("json_extraction");
            throw new IllegalStateException(String.format(
                    "Failed to extract items from JSON response using path '%s' for source '%s': %s",
                    restConfig.getDataPath(), sourceConfig.getName(), e.getMessage()), e);
        }
    }

    /** Whether {@code dataPath} exists in the response, even with a {@code null} value. */
    private boolean dataPathExists(String jsonResponse) {
        try {
            JsonPath.using(jsonPathConfig.setOptions()).parse(jsonResponse).read(restConfig.getDataPath());
            return true;
        } catch (PathNotFoundException e) {
            return false;
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  JSON to GenericRecord conversion
    // ─────────────────────────────────────────────────────────────────────────

    private GenericRecord convertJsonToRecord(Object item) {
        if (!(item instanceof Map<?, ?> jsonItem)) {
            throw new InvalidRecordException("Item is not a JSON object");
        }
        Map<String, Object> recordData = new HashMap<>();

        for (ColumnConfig column : sourceConfig.getColumns()) {
            String columnName = column.getName();
            String jsonPathExpr = column.getJsonPath();

            Object value;
            if (jsonPathExpr != null && !jsonPathExpr.isBlank()) {
                // Use custom JsonPath expression
                value = JsonPath.using(jsonPathConfig)
                        .parse(jsonItem)
                        .read(jsonPathExpr);
            } else {
                // Direct mapping: column name = JSON key
                value = jsonItem.get(columnName);
            }

            // Type conversion
            Object convertedValue = columnValueConverter.convert(
                    columnValueConverter.applyMissingValueRules(value, column), column);
            recordData.put(columnName, convertedValue);
        }

        return new GenericRecord(recordData);
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  URL building
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Builds the final request URI with every query parameter value fully encoded.
     *
     * <p>Values go through URI template variables and {@code encode()} so that reserved
     * characters are percent-encoded: {@code +} in a base64 cursor (otherwise decoded as a
     * space by the server), {@code &}/{@code =} in a job parameter (otherwise able to inject
     * extra query parameters) and {@code {}} (otherwise parsed as a template variable and
     * rejected). A {@link URI} is returned because {@code RestTemplate} re-encodes a
     * {@code String} URL, which would double-encode the {@code %} signs.</p>
     */
    private URI buildUrl(String baseUrl, Map<String, String> queryParams) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl);
        Map<String, Object> variables = new HashMap<>();

        int index = 0;
        for (Map.Entry<String, String> param : queryParams.entrySet()) {
            String variable = "p" + index++;
            builder.queryParam(param.getKey(), "{" + variable + "}");
            variables.put(variable, param.getValue());
        }

        return builder.encode().buildAndExpand(variables).toUri();
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Variable resolution (bind variables + env vars)
    // ─────────────────────────────────────────────────────────────────────────

    private String resolveVariables(String input, String context) {
        return VariableResolver.resolve(input, jobParameters, context);
    }

    private Map<String, String> resolveQueryParams() {
        Map<String, String> resolved = new HashMap<>();

        for (Map.Entry<String, String> entry : restConfig.getQueryParams().entrySet()) {
            String key = entry.getKey();
            String value = resolveVariables(entry.getValue(), "rest.queryParams." + key);
            resolved.put(key, value);
        }

        return resolved;
    }

    private HttpHeaders buildHeaders() {
        HttpHeaders headers = new HttpHeaders();

        for (Map.Entry<String, String> entry : restConfig.getHeaders().entrySet()) {
            String key = entry.getKey();
            String value = resolveVariables(entry.getValue(), "rest.headers." + key);
            headers.set(key, value);
        }

        return headers;
    }

    private HttpEntity<String> buildRequestEntity() {
        if (resolvedBody == null) {
            return new HttpEntity<>(resolvedHeaders);
        }

        if (!resolvedHeaders.containsHeader(HttpHeaders.CONTENT_TYPE)) {
            resolvedHeaders.setContentType(MediaType.APPLICATION_JSON);
        }

        return new HttpEntity<>(resolvedBody, resolvedHeaders);
    }
}