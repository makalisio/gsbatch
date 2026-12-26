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

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.makalisio.gsbatch.core.exception.InvalidRecordException;
import org.makalisio.gsbatch.core.model.ColumnConfig;
import org.makalisio.gsbatch.core.model.GenericRecord;
import org.makalisio.gsbatch.core.model.SoapConfig;
import org.makalisio.gsbatch.core.model.SourceConfig;
import org.springframework.batch.infrastructure.item.ExecutionContext;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class SoapGenericItemReaderTest {

    private static final String ENVELOPE_OPEN =
            "<soapenv:Envelope xmlns:soapenv=\"http://schemas.xmlsoap.org/soap/envelope/\">";

    // ── Lecture nominale ─────────────────────────────────────────────────────

    @Test
    void read_normalResponse_extractsRecords() throws Exception {
        String response = ENVELOPE_OPEN
                + "<soapenv:Body><GetTradesResponse>"
                + "<trade><tradeId>T1</tradeId></trade>"
                + "<trade><tradeId>T2</tradeId></trade>"
                + "</GetTradesResponse></soapenv:Body></soapenv:Envelope>";

        SoapGenericItemReader reader = reader(request -> response);
        reader.open(new ExecutionContext());

        GenericRecord first = reader.read();
        GenericRecord second = reader.read();

        assertThat(first).isNotNull();
        assertThat(first.getString("tradeId")).isEqualTo("T1");
        assertThat(second).isNotNull();
        assertThat(second.getString("tradeId")).isEqualTo("T2");
        assertThat(reader.read()).isNull();

        reader.close();
    }

    @Test
    void read_decimalColumn_keepsExactValue() throws Exception {
        String response = ENVELOPE_OPEN
                + "<soapenv:Body><GetTradesResponse>"
                + "<trade><tradeId>12345678901234567.89</tradeId></trade>"
                + "</GetTradesResponse></soapenv:Body></soapenv:Envelope>";

        SoapGenericItemReader reader = reader(request -> response, "DECIMAL");
        reader.open(new ExecutionContext());

        assertThat(reader.read().get("tradeId")).isEqualTo(new BigDecimal("12345678901234567.89"));

        reader.close();
    }

    @Test
    void read_invalidItem_isRejectedAloneInsteadOfFailingTheResponse() throws Exception {
        String response = ENVELOPE_OPEN
                + "<soapenv:Body><GetTradesResponse>"
                + "<trade><tradeId>1.5</tradeId></trade>"
                + "<trade><tradeId>N/A</tradeId></trade>"
                + "<trade><tradeId>3.5</tradeId></trade>"
                + "</GetTradesResponse></soapenv:Body></soapenv:Envelope>";
        SoapGenericItemReader reader = reader(request -> response, "DECIMAL");
        ExecutionContext context = new ExecutionContext();
        reader.open(context);

        assertThat(reader.read().get("tradeId")).isEqualTo(new BigDecimal("1.5"));
        assertThatThrownBy(reader::read)
                .isInstanceOfSatisfying(InvalidRecordException.class, e -> assertThat(e.getPosition()).isEqualTo(2L));
        assertThat(reader.read().get("tradeId")).isEqualTo(new BigDecimal("3.5"));
        assertThat(reader.read()).isNull();

        reader.update(context);
        assertThat(context.getInt(SoapGenericItemReader.ITEMS_READ_KEY)).isEqualTo(3);
    }

    // ── SOAP Fault ───────────────────────────────────────────────────────────

    @Test
    void read_soapFault_throwsWithFaultString() {
        String response = ENVELOPE_OPEN
                + "<soapenv:Body><soapenv:Fault>"
                + "<faultstring>Invalid trade date</faultstring>"
                + "</soapenv:Fault></soapenv:Body></soapenv:Envelope>";

        SoapGenericItemReader reader = reader(request -> response);
        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SOAP Fault")
                .hasMessageContaining("Invalid trade date");
    }

    // ── Durcissement XXE ─────────────────────────────────────────────────────

    @Test
    void read_responseWithDoctype_isRejected() {
        // A DOCTYPE in a SOAP message is forbidden by the SOAP spec and is the
        // vector for XXE (local file disclosure / SSRF via external entities)
        String malicious = "<?xml version=\"1.0\"?>"
                + "<!DOCTYPE root [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
                + ENVELOPE_OPEN
                + "<soapenv:Body><GetTradesResponse>"
                + "<trade><tradeId>&xxe;</tradeId></trade>"
                + "</GetTradesResponse></soapenv:Body></soapenv:Envelope>";

        SoapGenericItemReader reader = reader(request -> malicious);
        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read)
                .hasMessageContaining("DOCTYPE");
    }

    // ── Metrics ──────────────────────────────────────────────────────────────

    @Test
    void read_normalResponse_recordsItemAndCallMetrics() throws Exception {
        String response = ENVELOPE_OPEN
                + "<soapenv:Body><GetTradesResponse>"
                + "<trade><tradeId>T1</tradeId></trade>"
                + "</GetTradesResponse></soapenv:Body></soapenv:Envelope>";

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SoapGenericItemReader reader = reader(request -> response, registry);
        reader.open(new ExecutionContext());

        reader.read();
        reader.read();
        reader.close();

        assertThat(registry.get("gsbatch.reader.items")
                .tag("source", "trades").tag("component", "soap-reader")
                .counter().count()).isEqualTo(1.0);
        assertThat(registry.get("gsbatch.reader.calls")
                .tag("source", "trades").tag("component", "soap-reader")
                .timer().count()).isEqualTo(1L);
    }

    @Test
    void read_soapFault_recordsErrorMetric() {
        String response = ENVELOPE_OPEN
                + "<soapenv:Body><soapenv:Fault>"
                + "<faultstring>Invalid trade date</faultstring>"
                + "</soapenv:Fault></soapenv:Body></soapenv:Envelope>";

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SoapGenericItemReader reader = reader(request -> response, registry);
        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read).isInstanceOf(IllegalStateException.class);

        assertThat(registry.get("gsbatch.errors")
                .tag("source", "trades").tag("component", "soap-reader")
                .tag("error", "soap_fault")
                .counter().count()).isEqualTo(1.0);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private SoapGenericItemReader reader(SoapGenericItemReader.SoapClient soapClient,
                                          SimpleMeterRegistry meterRegistry) {
        SourceConfig sourceConfig = new SourceConfig();
        sourceConfig.setName("trades");
        sourceConfig.setType("SOAP");

        ColumnConfig tradeId = new ColumnConfig();
        tradeId.setName("tradeId");
        tradeId.setType("STRING");
        sourceConfig.setColumns(List.of(tradeId));

        SoapConfig soapConfig = new SoapConfig();
        soapConfig.setEndpoint("https://example.org/TradeService");
        soapConfig.setSoapAction("http://example.org/GetTrades");
        soapConfig.setRequestTemplate(ENVELOPE_OPEN
                + "<soapenv:Body><GetTrades/></soapenv:Body></soapenv:Envelope>");
        soapConfig.setDataPath("//trade");
        sourceConfig.setSoap(soapConfig);

        return new SoapGenericItemReader(sourceConfig, soapConfig, Map.of(), soapClient, meterRegistry);
    }

    private SoapGenericItemReader reader(SoapGenericItemReader.SoapClient soapClient) {
        return reader(soapClient, "STRING");
    }

    private SoapGenericItemReader reader(SoapGenericItemReader.SoapClient soapClient, String tradeIdType) {
        SourceConfig sourceConfig = new SourceConfig();
        sourceConfig.setName("trades");
        sourceConfig.setType("SOAP");

        ColumnConfig tradeId = new ColumnConfig();
        tradeId.setName("tradeId");
        tradeId.setType(tradeIdType);
        sourceConfig.setColumns(List.of(tradeId));

        SoapConfig soapConfig = new SoapConfig();
        soapConfig.setEndpoint("https://example.org/TradeService");
        soapConfig.setSoapAction("http://example.org/GetTrades");
        soapConfig.setRequestTemplate(ENVELOPE_OPEN
                + "<soapenv:Body><GetTrades/></soapenv:Body></soapenv:Envelope>");
        soapConfig.setDataPath("//trade");
        sourceConfig.setSoap(soapConfig);

        return new SoapGenericItemReader(sourceConfig, soapConfig, Map.of(), soapClient);
    }

    // ── Détection structurelle des SOAP Fault ────────────────────────────────

    @Test
    void read_soap12FaultWithEnvPrefix_isDetected() {
        // SOAP 1.2, "env" prefix and Reason/Text: none of the old hard-coded prefixes matched
        String response = "<env:Envelope xmlns:env=\"http://www.w3.org/2003/05/soap-envelope\">"
                + "<env:Body><env:Fault><env:Code><env:Value>env:Sender</env:Value></env:Code>"
                + "<env:Reason><env:Text xml:lang=\"en\">Bad trade date</env:Text></env:Reason>"
                + "</env:Fault></env:Body></env:Envelope>";

        SoapGenericItemReader reader = reader(request -> response);
        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SOAP Fault")
                .hasMessageContaining("Bad trade date");
    }

    @Test
    void read_soap11FaultWithCustomPrefix_isDetected() {
        String response = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                + "<s:Body><s:Fault><faultcode>s:Server</faultcode>"
                + "<faultstring>Backend down</faultstring></s:Fault></s:Body></s:Envelope>";

        SoapGenericItemReader reader = reader(request -> response);
        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Backend down");
    }

    @Test
    void read_faultWithNamespaceAwareDisabled_isDetected() {
        String response = "<soapenv:Envelope xmlns:soapenv=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                + "<soapenv:Body><soapenv:Fault><faultstring>No ns mode</faultstring>"
                + "</soapenv:Fault></soapenv:Body></soapenv:Envelope>";

        SoapGenericItemReader reader = reader(request -> response, false);
        reader.open(new ExecutionContext());

        assertThatThrownBy(reader::read)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No ns mode");
    }

    @Test
    void read_businessElementNamedFault_isNotMistakenForSoapFault() throws Exception {
        // A data element containing the word "Fault" (or a non-SOAP Fault under Body)
        // must not abort the job
        String response = ENVELOPE_OPEN
                + "<soapenv:Body><GetTradesResponse>"
                + "<trade><tradeId>soap:Fault-ish</tradeId></trade>"
                + "</GetTradesResponse></soapenv:Body></soapenv:Envelope>";

        SoapGenericItemReader reader = reader(request -> response);
        reader.open(new ExecutionContext());

        assertThat(reader.read().getString("tradeId")).isEqualTo("soap:Fault-ish");
    }

    @Test
    void read_nonSoapFaultElementUnderBody_isNotMistakenForSoapFault() throws Exception {
        String response = ENVELOPE_OPEN
                + "<soapenv:Body><x:Fault xmlns:x=\"http://example.org/business\"/>"
                + "<GetTradesResponse><trade><tradeId>T1</tradeId></trade></GetTradesResponse>"
                + "</soapenv:Body></soapenv:Envelope>";

        SoapGenericItemReader reader = reader(request -> response);
        reader.open(new ExecutionContext());

        assertThat(reader.read().getString("tradeId")).isEqualTo("T1");
    }

    // ── Restart ──────────────────────────────────────────────────────────────

    private static final String THREE_TRADES = ENVELOPE_OPEN
            + "<soapenv:Body><GetTradesResponse>"
            + "<trade><tradeId>T1</tradeId></trade>"
            + "<trade><tradeId>T2</tradeId></trade>"
            + "<trade><tradeId>T3</tradeId></trade>"
            + "</GetTradesResponse></soapenv:Body></soapenv:Envelope>";

    @Test
    void update_storesNumberOfItemsRead() throws Exception {
        SoapGenericItemReader reader = reader(request -> THREE_TRADES);
        ExecutionContext context = new ExecutionContext();
        reader.open(context);

        reader.read();
        reader.read();
        reader.update(context);

        assertThat(context.getInt(SoapGenericItemReader.ITEMS_READ_KEY)).isEqualTo(2);
    }

    @Test
    void open_afterRestart_skipsAlreadyCommittedItems() throws Exception {
        SoapGenericItemReader reader = reader(request -> THREE_TRADES);
        ExecutionContext context = new ExecutionContext();
        context.putInt(SoapGenericItemReader.ITEMS_READ_KEY, 2);

        reader.open(context);

        assertThat(reader.read().getString("tradeId")).isEqualTo("T3");
        assertThat(reader.read()).isNull();

        reader.update(context);
        assertThat(context.getInt(SoapGenericItemReader.ITEMS_READ_KEY)).isEqualTo(3);
    }

    @Test
    void open_afterRestartWithMoreCommittedThanAvailable_endsCleanly() throws Exception {
        SoapGenericItemReader reader = reader(request -> THREE_TRADES);
        ExecutionContext context = new ExecutionContext();
        context.putInt(SoapGenericItemReader.ITEMS_READ_KEY, 10);

        reader.open(context);

        assertThat(reader.read()).isNull();
    }

    private SoapGenericItemReader reader(SoapGenericItemReader.SoapClient soapClient,
                                          boolean namespaceAware) {
        SourceConfig sourceConfig = new SourceConfig();
        sourceConfig.setName("trades");
        sourceConfig.setType("SOAP");

        ColumnConfig tradeId = new ColumnConfig();
        tradeId.setName("tradeId");
        tradeId.setType("STRING");
        sourceConfig.setColumns(List.of(tradeId));

        SoapConfig soapConfig = new SoapConfig();
        soapConfig.setEndpoint("https://example.org/TradeService");
        soapConfig.setSoapAction("http://example.org/GetTrades");
        soapConfig.setRequestTemplate(ENVELOPE_OPEN
                + "<soapenv:Body><GetTrades/></soapenv:Body></soapenv:Envelope>");
        soapConfig.setDataPath("//trade");
        soapConfig.setNamespaceAware(namespaceAware);
        sourceConfig.setSoap(soapConfig);

        return new SoapGenericItemReader(sourceConfig, soapConfig, Map.of(), soapClient);
    }
}
