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

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.makalisio.gsbatch.core.metrics.GsbatchMetrics;
import org.makalisio.gsbatch.core.exception.InvalidRecordException;
import org.makalisio.gsbatch.core.model.ColumnConfig;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.model.SoapConfig;
import org.makalisio.gsbatch.core.model.SourceConfig;
import org.makalisio.gsbatch.core.util.VariableResolver;
import org.springframework.batch.infrastructure.item.ItemStreamReader;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import java.io.StringReader;
import java.util.*;
import java.util.regex.Matcher;

/**
 * SOAP WebService ItemReader with XPath extraction.
 *
 * <p>Features:</p>
 * <ul>
 *   <li>SOAP 1.1/1.2 support</li>
 *   <li>Bind variable resolution (:paramName from jobParameters)</li>
 *   <li>Environment variable resolution (${VAR})</li>
 *   <li>XPath extraction from SOAP response</li>
 *   <li>WS-Security UsernameToken authentication (PasswordText/PasswordDigest)</li>
 *   <li>Single call (no pagination - Q3: NONE)</li>
 *   <li>SOAP Fault causes immediate failure (Q4: B)</li>
 * </ul>
 *
 * @author Makalisio
 * @since 0.0.1
 */
@Slf4j
public class SoapGenericItemReader implements ItemStreamReader<GenericRecord> {

    private final SourceConfig sourceConfig;
    private final SoapConfig soapConfig;
    private final Map<String, Object> jobParameters;
    private final SoapClient soapClient;

    // XML nodes of the SOAP response, converted one by one in read() so that an invalid
    // item is rejected alone instead of failing the whole response
    private Queue<Node> buffer = new LinkedList<>();
    private int itemsRead = 0;
    private boolean responseFetched = false;

    /**
     * ExecutionContext key holding how many items were handed to the step. Persisted on
     * every chunk commit so a restarted execution resumes after the committed items
     * instead of re-ingesting them.
     */
    static final String ITEMS_READ_KEY = "gsbatch.reader.itemsRead";

    // Items already committed by a previous execution, to be skipped on restart
    private int itemsToSkip = 0;

    private final XPath xpath = XPathFactory.newInstance().newXPath();
    private final ColumnValueConverter columnValueConverter = new ColumnValueConverter();
    private final GsbatchMetrics metrics;

    /**
     * @param sourceConfig  source configuration from YAML
     * @param soapConfig    SOAP-specific configuration
     * @param jobParameters job parameters for bind variable resolution
     * @param soapClient    configured SOAP client with auth
     */
    public SoapGenericItemReader(SourceConfig sourceConfig,
                                  SoapConfig soapConfig,
                                  Map<String, Object> jobParameters,
                                  SoapClient soapClient) {
        this(sourceConfig, soapConfig, jobParameters, soapClient, new SimpleMeterRegistry());
    }

    /**
     * @param sourceConfig  source configuration from YAML
     * @param soapConfig    SOAP-specific configuration
     * @param jobParameters job parameters for bind variable resolution
     * @param soapClient    configured SOAP client with auth
     * @param meterRegistry registry to publish {@code gsbatch.*} metrics to
     */
    public SoapGenericItemReader(SourceConfig sourceConfig,
                                  SoapConfig soapConfig,
                                  Map<String, Object> jobParameters,
                                  SoapClient soapClient,
                                  MeterRegistry meterRegistry) {
        this.sourceConfig = sourceConfig;
        this.soapConfig = soapConfig;
        this.jobParameters = Collections.unmodifiableMap(jobParameters);
        this.soapClient = soapClient;
        this.metrics = new GsbatchMetrics(meterRegistry, sourceConfig.getName(), "soap-reader");

        log.info("SoapGenericItemReader initialized for source '{}'", sourceConfig.getName());
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  ItemStreamReader implementation
    // ─────────────────────────────────────────────────────────────────────────

    @Override
    public void open(org.springframework.batch.infrastructure.item.ExecutionContext executionContext) {
        log.info("Opening SOAP reader for source '{}'", sourceConfig.getName());

        responseFetched = false;
        itemsRead = 0;
        buffer.clear();

        // Restart: the single SOAP response is fetched again and the items committed
        // by the previous execution are skipped.
        itemsToSkip = executionContext.containsKey(ITEMS_READ_KEY)
                ? executionContext.getInt(ITEMS_READ_KEY) : 0;
        if (itemsToSkip > 0) {
            log.info("SOAP reader restarting for source '{}' - skipping {} already committed item(s)",
                    sourceConfig.getName(), itemsToSkip);
        }

        log.info("SOAP reader opened - endpoint: {}, SOAPAction: {}", 
                 soapConfig.getEndpoint(), soapConfig.getSoapAction());
    }

    @Override
    public GenericRecord read() throws Exception {
        // Fetch SOAP response on first read call (lazy loading)
        if (!responseFetched) {
            fetchSoapResponse();
            responseFetched = true;
        }

        while (itemsToSkip > 0) {
            if (buffer.poll() == null) {
                log.warn("Source '{}' - SOAP response holds fewer items than the {} already committed " +
                        "by the previous execution; {} item(s) could not be skipped",
                        sourceConfig.getName(), itemsRead + itemsToSkip, itemsToSkip);
                itemsToSkip = 0;
                break;
            }
            itemsRead++;
            itemsToSkip--;
        }

        // Poll next item from buffer
        Node node = buffer.poll();
        if (node == null) {
            return null;
        }
        // Counted before the conversion: a rejected item is consumed too, so a restart
        // must skip it like the others
        itemsRead++;
        GenericRecord record;
        try {
            record = convertNodeToRecord(node, xpath);
        } catch (InvalidRecordException e) {
            metrics.error("invalid_record");
            throw new InvalidRecordException(e.getMessage(), e, (long) itemsRead);
        } catch (Exception e) {
            metrics.error("xml_extraction");
            throw e;
        }
        record.setSourcePosition((long) itemsRead);
        metrics.itemsRead(1);
        return record;
    }

    @Override
    public void update(org.springframework.batch.infrastructure.item.ExecutionContext executionContext) {
        executionContext.putInt(ITEMS_READ_KEY, itemsRead);
    }

    @Override
    public void close() {
        log.info("Closing SOAP reader for source '{}' - total items read: {}", 
                 sourceConfig.getName(), itemsRead);
        buffer.clear();
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  SOAP call and XML processing
    // ─────────────────────────────────────────────────────────────────────────

    private void fetchSoapResponse() throws Exception {
        log.debug("Preparing SOAP request for source '{}'", sourceConfig.getName());

        // Build SOAP request from template with bind variables
        String soapRequest = buildSoapRequest();
        log.debug("SOAP request built: {} characters", soapRequest.length());

        // Execute SOAP call
        String soapResponse;
        try {
            soapResponse = metrics.recordCall(() -> soapClient.call(soapRequest));
        } catch (Exception e) {
            metrics.error("soap_call");
            throw e;
        }
        log.debug("SOAP response received: {} characters", soapResponse.length());

        // Parse once: used both for Fault detection and item extraction
        Document doc;
        try {
            doc = parseXml(soapResponse);
        } catch (Exception e) {
            metrics.error("xml_extraction");
            throw e;
        }

        // Check for SOAP Fault (Q4: B - always fail on fault)
        Node fault = findSoapFault(doc);
        if (fault != null) {
            metrics.error("soap_fault");
            throw new IllegalStateException(
                "SOAP Fault received from endpoint: " + extractFaultString(fault));
        }

        // Extract items using XPath
        List<Node> items;
        try {
            items = extractItems(doc);
        } catch (Exception e) {
            metrics.error("xml_extraction");
            throw e;
        }
        log.info("Extracted {} items from SOAP response", items.size());

        buffer.addAll(items);
    }

    private String buildSoapRequest() {
        String template = soapConfig.getRequestTemplate();

        // Resolve each configured param's value up front, keyed by placeholder name
        Map<String, String> resolvedParams = new HashMap<>();
        for (Map.Entry<String, String> param : soapConfig.getRequestParams().entrySet()) {
            String paramName = param.getKey();
            String resolvedValue = resolveVariables(param.getValue(), "soap.requestParams." + paramName);
            resolvedParams.put(paramName, resolvedValue);
        }

        // Substitute :paramName tokens in a single word-bounded pass so a shorter
        // name that is a prefix of another (e.g. "status" / "statusCode") cannot
        // corrupt the longer placeholder, unlike a plain String.replace would.
        Matcher matcher = VariableResolver.BIND_PARAM_PATTERN.matcher(template);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String paramName = matcher.group(1).substring(1);
            String resolvedValue = resolvedParams.get(paramName);
            String replacement = resolvedValue != null ? escapeXml(resolvedValue) : matcher.group();
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);

        return sb.toString();
    }

    private static final String SOAP_11_NS = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String SOAP_12_NS = "http://www.w3.org/2003/05/soap-envelope";

    // local-name() based so it matches whatever prefix the service uses
    // (soap:, soapenv:, env:, SOAP-ENV:, ...) and works with namespaceAware on or off
    private static final String FAULT_XPATH =
            "/*[local-name()='Envelope']/*[local-name()='Body']/*[local-name()='Fault']";

    /**
     * Returns the {@code Envelope/Body/Fault} element of the response, or {@code null}.
     * Detected structurally rather than by searching for a prefixed string, so a Fault
     * is caught regardless of the namespace prefix and a business element that merely
     * contains the text "Fault" is not mistaken for one.
     */
    private Node findSoapFault(Document doc) throws Exception {
        Node fault = (Node) XPathFactory.newInstance().newXPath()
                .evaluate(FAULT_XPATH, doc, XPathConstants.NODE);
        if (fault == null) {
            return null;
        }
        String ns = fault.getNamespaceURI();
        // ns is null when the parser is not namespace-aware; otherwise it must be SOAP's
        boolean soapNamespace = ns == null || SOAP_11_NS.equals(ns) || SOAP_12_NS.equals(ns);
        return soapNamespace ? fault : null;
    }

    private String extractFaultString(Node fault) {
        try {
            // SOAP 1.1: <faultstring>; SOAP 1.2: <Reason><Text>
            String faultString = (String) XPathFactory.newInstance().newXPath().evaluate(
                "(.//*[local-name()='faultstring'] | .//*[local-name()='Reason']/*[local-name()='Text'])[1]",
                fault, XPathConstants.STRING);

            return (faultString == null || faultString.isBlank())
                    ? "Unknown SOAP Fault" : faultString.trim();
        } catch (Exception e) {
            return "Failed to parse SOAP Fault: " + e.getMessage();
        }
    }

    private List<Node> extractItems(Document doc) throws Exception {
        // Extract nodes matching dataPath
        NodeList nodes = (NodeList) xpath.evaluate(
            soapConfig.getDataPath(), doc, XPathConstants.NODESET);

        if (nodes == null || nodes.getLength() == 0) {
            log.warn("XPath '{}' returned 0 nodes", soapConfig.getDataPath());
            return Collections.emptyList();
        }

        log.debug("XPath matched {} nodes", nodes.getLength());

        List<Node> items = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            items.add(nodes.item(i));
        }

        return items;
    }

    private GenericRecord convertNodeToRecord(Node node, XPath xpath) throws Exception {
        Map<String, Object> recordData = new HashMap<>();

        for (ColumnConfig column : sourceConfig.getColumns()) {
            String columnName = column.getName();
            String xpathExpr = column.getXpath();

            if (xpathExpr == null || xpathExpr.isBlank()) {
                // Default: ./columnName/text()
                xpathExpr = "./" + columnName + "/text()";
            }

            // Evaluate XPath relative to current node
            String value = (String) xpath.evaluate(xpathExpr, node, XPathConstants.STRING);

            // Type conversion: XPath text() is blank rather than null when a node
            // is missing/empty, and blank means "no value" here, same as a JSON null.
            Object effective = columnValueConverter.applyMissingValueRules(value, column);
            Object convertedValue = (effective == null || (effective instanceof String str && str.isBlank()))
                    ? null
                    : columnValueConverter.convert(effective, column);
            recordData.put(columnName, convertedValue);
        }

        return new GenericRecord(recordData);
    }

    private Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(soapConfig.isNamespaceAware());
        // Harden against XXE: SOAP messages must not contain a DTD (SOAP 1.1 §3,
        // SOAP 1.2 Part 1 §5), so a DOCTYPE in a response is always illegitimate
        // and rejecting it closes off external-entity file disclosure and SSRF.
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        return builder.parse(new InputSource(new StringReader(xml)));
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Variable resolution
    // ─────────────────────────────────────────────────────────────────────────

    private String resolveVariables(String input, String context) {
        return VariableResolver.resolve(input, jobParameters, context);
    }

    private String escapeXml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
                    .replace("\"", "&quot;")
                    .replace("'", "&apos;");
    }

    /**
     * SOAP client interface for making SOAP calls.
     * Implemented by SoapGenericItemReaderBuilder.
     */
    public interface SoapClient {
        /**
         * Execute a SOAP call.
         *
         * @param soapRequest SOAP envelope XML
         * @return SOAP response XML
         * @throws Exception if the call fails
         */
        String call(String soapRequest) throws Exception;
    }
}
