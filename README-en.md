# GSBatch — Documentation

**Generic Spring Batch ingestion framework**
Stack: Java 21 · Spring Boot 4.2.x · Spring Batch 6

> **Version 3.0 — safer data, with breaking changes.** Read [Migration](#11-migration) before upgrading. 2.0.0 is not recommended for financial data: it can round amounts and hide errors.

> Documentation available in: [Français](README-fr.md) · **English**

---

## Table of Contents

1. [Overview](#1-overview)
2. [Architecture](#2-architecture)
3. [YAML Configuration Reference](#3-yaml-configuration-reference)
4. [Source Types](#4-source-types)
   - [CSV](#41-csv)
   - [SQL](#42-sql)
   - [REST](#43-rest)
   - [SOAP](#44-soap)
5. [Implementing a New Source (backoffice guide)](#5-implementing-a-new-source-backoffice-guide)
6. [Spring Batch 6 Best Practices](#6-spring-batch-6-best-practices)
7. [Tests](#7-tests)
8. [Operations](#8-operations)
9. [Common Error Troubleshooting](#9-common-error-troubleshooting)
10. [Roadmap](#10-roadmap)
11. [Migration](#11-migration)

---

## 1. Overview

gsbatch is a **library** (JAR, not executable) that provides a generic, configuration-driven data ingestion framework. Consumer applications (e.g. backoffice) depend on this JAR and supply:

- their own YAML configuration files (`classpath:ingestion/{sourceName}.yml`)
- their own SQL write files, or business beans (`{sourceName}Writer`, `{sourceName}Processor`)

### Core Principle

> A single generic job, parameterized by `sourceName`. A simple flow only takes a YAML and an SQL file, no Java code.

The framework provides:

- Single generic job with 3 steps (preprocessing, ingestion, postprocessing)
- YAML loader with caching
- Factories: Reader, Processor, Writer
- Builders: CSV, SQL, REST, SOAP

The framework does not contain:

- Business logic
- Concrete Writers or Processors
- Application-specific YAML files

### Current Limitations

- **No native file writer**: to produce a file, write a Java writer. Native writers run SQL.
- **REST**: `OAUTH2_CLIENT_CREDENTIALS` authentication and `LINK_HEADER` pagination are recognized in the YAML but not implemented yet: the job fails if they are used.
- **No XA transaction**: see [Writing to a Secondary Database](#writing-to-a-secondary-database).
- **CSV**: no thousands separator.

---

## 2. Architecture

### Execution Flow

```
JobParameters (sourceName, ...)
  → YamlSourceConfigLoader.load(sourceName)
      classpath:ingestion/{sourceName}.yml
  → GenericIngestionJob (3 steps):
      1. genericPreprocessingStep   @JobScope  → GenericTasklet (SQL or Java bean)
      2. genericIngestionStep       @JobScope  → Reader → Processor → Writer (@StepScope)
      3. genericPostprocessingStep  @JobScope  → GenericTasklet (SQL or Java bean)
```

### Main Components

#### Job, Steps and Beans

Defined in `GenericIngestionJobConfig`:

| Bean | Scope | Role |
|------|-------|------|
| `genericIngestionJob` | singleton | Runs the 3 steps above in order |
| `genericPreprocessingStep`, `genericPostprocessingStep` | `@JobScope` | `GenericTasklet`, no-op if `enabled=false` |
| `genericIngestionStep` | `@JobScope` | Reads, processes and writes in chunks of `chunkSize` |
| `genericIngestionReader`, `genericIngestionProcessor`, `genericIngestionWriter` | `@StepScope` | Created by the factories from the YAML of `sourceName` |

#### YamlSourceConfigLoader

```java
@Component
public class YamlSourceConfigLoader {

    @Cacheable(value = "sourceConfigs", key = "#sourceName")
    public SourceConfig load(String sourceName) {
        // Loads classpath:ingestion/{sourceName}.yml
        // Validates and returns the config
    }
}
```

Features: `@Cacheable` cache, automatic validation, fine-grained exception handling, secure SnakeYAML (typed to `SourceConfig`).

### Key Data Models

#### GenericRecord

Flexible key-value container carrying a single row across all steps.

```java
public class GenericRecord {
    void    put(String name, Object value)
    Object  get(String name)
    String  getString(String name)
    Integer getInteger(String name)
    Double  getDouble(String name)
    BigDecimal getBigDecimal(String name)   // amounts: exact
    Long    getLong(String name)
    Map<String, Object> getValues()   // unmodifiable
}
```

#### SourceConfig

YAML root object. Fields common to all types:

| Field | Type | Description |
|-------|------|-------------|
| `name` | String | Source identifier (= `sourceName`) |
| `type` | String | `CSV`, `SQL`, `REST`, `SOAP` |
| `chunkSize` | int | Spring Batch chunk size |
| `columns` | List\<ColumnConfig\> | Column definitions |
| `writer` | WriterConfig | Writer configuration (optional) |
| `preprocessing` | StepConfig | Pre-processing (optional) |
| `postprocessing` | StepConfig | Post-processing (optional) |

#### ColumnConfig

| Field | Description |
|-------|-------------|
| `name` | Column name |
| `type` | `STRING`, `INTEGER`, `LONG`, `DECIMAL` (exact, `BigDecimal`), `DOUBLE`, `DATE`, `DATETIME`, `BOOLEAN` |
| `format` | Format for `DATE` and `DATETIME` (ignored for other types) |
| `required` | Fails the read if the value is missing or blank (unless `defaultValue` is set) |
| `defaultValue` | Used when the value is missing or blank, then converted to the column `type` |
| `jsonPath` | JsonPath extraction (REST) |
| `xpath` | XPath extraction (SOAP) |

### Factories

#### GenericItemReaderFactory

| `type` | Builder | Reader returned |
|--------|---------|-----------------|
| `CSV` | `CsvGenericItemReaderBuilder` | `FlatFileItemReader<GenericRecord>` |
| `SQL` | `SqlGenericItemReaderBuilder` | `JdbcCursorItemReader<GenericRecord>` |
| `REST` | `RestGenericItemReaderBuilder` | `RestGenericItemReader` |
| `SOAP` | `SoapGenericItemReaderBuilder` | `SoapGenericItemReader` |

#### GenericItemProcessorFactory

- Looks for bean `{sourceName}Processor` → uses it if found
- Otherwise → pass-through (`item -> item`)

The processor is always **optional**.

#### GenericItemWriterFactory

Resolution in order:

1. `writer.type=SQL` → `SqlGenericItemWriter` (loads SQL file, binds the record fields; `jobParameters` are **not** bound)
2. `writer.type=JAVA` → looks up `writer.beanName`
3. No writer config → looks up `{sourceName}Writer` (convention, the job fails if the bean is missing)

#### GenericTasklet (pre/post processing)

- `type=SQL` → loads a SQL file, binds `jobParameters`, executes
- `type=JAVA` → runs the `beanName` bean (required), which implements `Tasklet`
- `enabled=false` or absent → no-op

### Variable Resolution

In REST/SOAP URLs, headers, parameters, request bodies and credentials:

- **Bind variables** `:paramName` → resolved from `jobParameters`
- **Environment variables** `${VAR_NAME}` → resolved from `System.getenv()`

In SQL files, only bind variables are resolved, as JDBC parameters: from `jobParameters` for a reader or a pre/post-processing file, from the record fields for a writer. In a SOAP template, they are resolved from `soap.requestParams`.

### SQL File Loading

`SqlFileLoader` resolves paths in order:
1. Absolute path
2. `classpath:` prefix
3. File system relative path

---

## 3. YAML Configuration Reference

### IDE Autocompletion & Validation (JSON Schema)

gsbatch ships a JSON Schema for `ingestion/{sourceName}.yml` files at
`src/main/resources/schema/gsbatch-source-config.schema.json`. It mirrors every
rule enforced by `SourceConfig.validate()` (and the nested `RestConfig`/
`SoapConfig`/`WriterConfig`/`StepConfig` validators), so typos and missing
required fields are flagged directly in the editor instead of failing at job
startup.

**VS Code** (with the [YAML extension](https://marketplace.visualstudio.com/items?itemName=redhat.vscode-yaml)):
add a magic comment at the top of each ingestion YAML file, pointing at the
schema copied/vendored into your project (or resolved from the gsbatch
dependency on disk):

```yaml
# yaml-language-server: $schema=../../path/to/gsbatch-source-config.schema.json
name: trades
type: CSV
path: "data/trades.csv"

columns:
  - name: trade_id
    type: STRING
```

Alternatively, map the pattern once for the whole project in `.vscode/settings.json`:

```json
{
  "yaml.schemas": {
    "./path/to/gsbatch-source-config.schema.json": "src/main/resources/ingestion/*.yml"
  }
}
```

**IntelliJ IDEA**: *Settings → Languages & Frameworks → Schemas and DTDs →
JSON Schema Mappings* → add the schema file and map it to the
`ingestion/*.yml` file pattern.

### Minimal Structure

```yaml
name: trades
type: CSV
chunkSize: 500
path: "data/trades.csv"

columns:
  - name: trade_id
    type: STRING
    required: true
  - name: amount
    type: DECIMAL
  - name: trade_date
    type: DATE
    format: "yyyy-MM-dd"
```

### Config Format Version

Every YAML file optionally supports `configVersion` (defaults to `1`, the
only version so far, so existing files need no change):

```yaml
configVersion: 1
name: trades
type: CSV
path: "data/trades.csv"

columns:
  - name: trade_id
    type: STRING
```

This exists so a future breaking change to the YAML shape can be rejected
with a clear "unsupported configVersion" error at config-load time, instead
of failing confusingly deep inside a reader once the format actually
diverges.

### With Pre/Post Processing

```yaml
name: trades
type: CSV
chunkSize: 500
path: "data/trades.csv"

preprocessing:
  enabled: true
  type: SQL
  sqlDirectory: classpath:sql
  sqlFile: trades_pre.sql

postprocessing:
  enabled: true
  type: JAVA
  beanName: tradesPostprocessor   # bean implementing Tasklet

columns:
  - name: trade_id
    type: STRING
```

### Writing to a Secondary Database

The step transaction only covers the primary database. To write elsewhere, declare the DataSource **and** its transaction manager, on `writer`, `preprocessing` or `postprocessing`:

```yaml
writer:
  type: SQL
  sqlDirectory: /opt/batch/sql
  sqlFile: merge_trades.sql
  dataSourceBean: reportingDataSource
  transactionManagerBean: reportingTransactionManager
```

- A chunk is written entirely or not at all. So are the statements of a pre/post-processing file.
- Without `transactionManagerBean`, or if it manages another database, the job fails before changing any data.
- With `type: JAVA`, `transactionManagerBean` runs the bean in a transaction of this manager.
- With several databases, mark the primary DataSource and transaction manager `@Primary`.

> **This is not an XA transaction.** The secondary database is committed first, then the primary one with the job progress. If the second commit fails, the chunk is written again on restart: use idempotent writes (`MERGE`), not plain `INSERT`s.

### With SQL Writer

```yaml
writer:
  type: SQL
  sqlDirectory: classpath:sql
  sqlFile: insert_trades.sql
  onError: SKIP
  skipLimit: 10
```

The SQL file holds a single statement, whose variables are named after the record fields:

```sql
INSERT INTO TRADES (trade_id, amount) VALUES (:trade_id, :amount)
```

#### Rejected records (`onError: SKIP`)

Only **data errors** are skipped, when reading, processing and writing: value that cannot be converted, missing required field, unreadable CSV line, constraint or column size violation. An HTTP failure, an unavailable database, an SQL or YAML mistake fail the job. Beyond `skipLimit` rejects, the job fails.

A Java processor or writer rejects a record by throwing `InvalidRecordException` (or a subclass).

Each reject is passed to the `RejectHandler` bean, with the source, execution, phase, position (line number for a CSV file) and error. Without a bean, it is logged. To store rejects in a table:

```java
@Bean
RejectHandler rejectHandler(DataSource dataSource) {
    return new JdbcRejectHandler(dataSource);   // GSBATCH_REJECT table
}
```

- Create the table first with `schema/gsbatch-reject-oracle.sql` or `schema/gsbatch-reject.sql` (standard SQL), both in the JAR.
- Use the database of the step's transaction manager: rejects are then committed with their chunk. If the job fails, the rejects of the last chunk, rolled back, are not stored.
- The record content is neither stored nor logged, but the error message may quote the invalid value: restrict access to the table.

---

## 4. Source Types

### 4.1 CSV

```yaml
name: trades
type: CSV
chunkSize: 500
path: "data/trades.csv"
delimiter: ";"
skipHeader: true

columns:
  - name: trade_id
    type: STRING
    required: true
  - name: instrument
    type: STRING
  - name: quantity
    type: INTEGER
  - name: price
    type: DECIMAL
  - name: trade_date
    type: DATE
    format: "yyyy-MM-dd"
```

**Implementation notes:**

- `FlatFileItemReader` implements `ItemStream` — do not call `afterPropertiesSet()` manually
- Spring Batch manages the lifecycle (`open` / `read` / `update` / `close`)

**Conversion**: each value is converted to the column `type`, and an invalid value fails the read. A blank optional value is `null` (or an empty string for `STRING`). Without a `type`, the value stays text. Numbers use a decimal point, or a comma with `decimalSeparator: ","` at source level: a number containing a dot is then rejected. Thousands separators are not supported, and `defaultValue` always uses a dot.

---

### 4.2 SQL

```yaml
name: orders
type: SQL
chunkSize: 1000
sqlDirectory: /opt/batch/sql
sqlFile: orders_new.sql

columns:
  - name: order_id
    type: STRING
  - name: customer_id
    type: STRING
  - name: amount
    type: DECIMAL
```

```sql
-- orders_new.sql
SELECT order_id, customer_id, amount
FROM   ORDERS
WHERE  status = :status          -- jobParameter 'status'
ORDER  BY order_id
```

**Declared columns**: when `columns` is set, the query must return every declared column, otherwise the read fails. Values keep their standard JDBC type (`BigDecimal`, `Timestamp`... and `String` for a `CLOB`); `required` and `defaultValue` apply to `NULL` or blank values.

---

### 4.3 REST

#### Full Configuration

```yaml
name: orders-api
type: REST
chunkSize: 100

rest:
  url: https://api.bank.com/v2/orders
  method: GET

  queryParams:
    status:      :status          # bind variable → jobParameter 'status'
    trade_date:  :process_date    # bind variable → jobParameter 'process_date'
    desk:        :desk

  headers:
    Accept:       application/json
    X-Client-Id:  backoffice-batch

  auth:
    type: API_KEY
    apiKey: ${API_KEY_ORDERS}     # environment variable
    headerName: X-Api-Key

  dataPath: $.data.orders         # JsonPath to the result array

  pagination:
    strategy:  PAGE_SIZE
    pageParam: page
    sizeParam: size
    pageSize:  100
    totalPath: $.meta.total       # optional, for logging

  connectionTimeout: 30000        # ms (default 30000)
  readTimeout: 60000              # ms (default 60000)

  retry:
    maxRetries: 3
    retryDelay: 2000              # ms
    retryOnHttpCodes: [429, 503, 504]

columns:
  - name: order_id
    type: STRING
    jsonPath: $.orderId
    required: true
  - name: customer_id
    type: STRING
    jsonPath: $.customer.id       # nested field
  - name: amount
    type: DECIMAL
    jsonPath: $.totalAmount
  - name: currency
    type: STRING                  # no jsonPath → JSON key = column name
  - name: order_date
    type: DATE
    format: "yyyy-MM-dd'T'HH:mm:ss'Z'"
    jsonPath: $.createdAt
```

### Restart and conversion behaviour (REST / SOAP)

- **Restart**: the REST and SOAP readers store the number of items read in the step `ExecutionContext` on every chunk commit. After a failure, a restarted execution re-fetches the data and skips the items already committed, so they are not ingested twice.
- **Type conversion**: a value that cannot be converted to the column `type` (e.g. `"12,5 EUR"` as `LONG`, or a date not matching `format`) fails the read with a message naming the column, value and type.
- **CURSOR pagination**: an API that returns the same cursor twice, or 100 consecutive empty pages while still returning a cursor, fails the job instead of looping forever.
- **SOAP Fault**: detected structurally (`Envelope/Body/Fault`, SOAP 1.1 and 1.2, any namespace prefix).


#### Authentication

| Type | Use case | Configuration |
|------|----------|---------------|
| `NONE` | Public API | `auth.type: NONE` |
| `API_KEY` | Static key in header | `apiKey: ${VAR}` · `headerName: X-Api-Key` |
| `BEARER` | Static Bearer token | `bearerToken: ${VAR}` |
| `OAUTH2_CLIENT_CREDENTIALS` | OAuth2 flow | Not yet implemented |

BEARER example:

```yaml
auth:
  type: BEARER
  bearerToken: ${BEARER_TOKEN}
```

Generated HTTP request:
```
Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...
```

#### Pagination Strategies

**NONE** — Single request, no pagination.

```yaml
pagination:
  strategy: NONE
```

**PAGE_SIZE** — Incremental page number.

```yaml
pagination:
  strategy: PAGE_SIZE
  pageParam: page
  sizeParam: size
  pageSize:  100
```

Generated calls: `GET /orders?page=0&size=100`, `page=1`, `page=2`...
Stops when: response is empty.

**OFFSET_LIMIT** — Incremental offset.

```yaml
pagination:
  strategy:    OFFSET_LIMIT
  offsetParam: offset
  limitParam:  limit
  pageSize:    100
```

Generated calls: `GET /orders?offset=0&limit=100`, `offset=100`...
Stops when: response is empty.

**CURSOR** — Cursor extracted from each response.

```yaml
pagination:
  strategy:   CURSOR
  cursorParam: cursor
  cursorPath:  $.meta.nextCursor
```

Stops when: `nextCursor` is null or absent.

**LINK_HEADER** — Next page URL in HTTP `Link` header. Not yet implemented.

#### JSON Extraction (JsonPath)

`dataPath` locates the result array within the response:

| dataPath | Expected JSON structure |
|----------|------------------------|
| `$.data.orders` | `{"data": {"orders": [...]}}` |
| `$.orders` | `{"orders": [...]}` |
| `$` | `[{...}, {...}]` (root array) |

`jsonPath` on a column maps a JSON key to the column name:

```yaml
columns:
  - name: order_id
    type: STRING
    jsonPath: $.orderId           # JSON key = 'orderId'
  - name: customer_id
    type: STRING
    jsonPath: $.customer.id       # nested extraction
  - name: currency
    type: STRING
    # no jsonPath → JSON key = 'currency'
```

#### Retry

| HTTP Code | Retry? | Reason |
|-----------|--------|--------|
| 200-299 | No | Success |
| 400 | No | Client error |
| 401 | No | Invalid credentials |
| 403 | No | Access denied |
| 429 | **Yes** | Rate limit |
| 503 | **Yes** | Temporary unavailability |
| 504 | **Yes** | Gateway timeout |

Retry flow:
```
Attempt 1: HTTP 429 → wait 2000ms → retry
Attempt 2: HTTP 429 → wait 2000ms → retry
Attempt 3: HTTP 429 → wait 2000ms → retry
Attempt 4: HTTP 429 → FAIL (maxRetries=3 exhausted)
```

To disable: `retry.maxRetries: 0`

---

### 4.4 SOAP

```yaml
name: trades-soap
type: SOAP
chunkSize: 200

soap:
  endpoint: https://ws.bank.com/trades
  soapAction: "urn:getTrades"
  soapVersion: "1.1"             # 1.1 or 1.2

  requestTemplate: |
    <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/">
      <soapenv:Body>
        <getTrades>
          <date>:tradeDate</date>
        </getTrades>
      </soapenv:Body>
    </soapenv:Envelope>

  requestParams:
    tradeDate: :process_date     # jobParameter 'process_date'

  auth:
    type: BASIC                  # NONE | BASIC | WS_SECURITY | CUSTOM_HEADER
    username: ${SOAP_USER}
    password: ${SOAP_PASS}

  dataPath: "//trade"            # XPath

columns:
  - name: trade_id
    type: STRING
    xpath: "tradeId"
  - name: amount
    type: DECIMAL
    xpath: "amount"
```

---

## 5. Implementing a New Source (backoffice guide)

No modifications to gsbatch are required to add a source.

### Checklist

1. Create `src/main/resources/ingestion/{source}.yml`
2. Create the data file if applicable (CSV, etc.)
3. Declare an SQL writer (`writer.type: SQL`), **or** create a Java writer `@Component("{source}Writer")`
4. Create the processor `@Component("{source}Processor")` — optional
5. Test with `sourceName={source}`

### Business Processor (optional)

```java
@Component("tradesProcessor")
public class TradesProcessor implements ItemProcessor<GenericRecord, GenericRecord> {

    @Override
    public GenericRecord process(GenericRecord item) throws Exception {
        String tradeId = item.getString("tradeId");
        if (tradeId == null || tradeId.isBlank()) {
            return null;   // null = record filtered out, no reject traced
        }
        // Enrichment
        if ("EUR".equals(item.getString("currency"))) {
            item.put("priceUSD", item.getBigDecimal("price").multiply(new BigDecimal("1.1")));
        }
        return item;
    }
}
```

Convention: `{sourceName}Processor` (e.g. `tradesProcessor` for source `trades`).

### Business Writer (when the SQL writer is not enough)

To insert into or update a table, prefer the [SQL writer](#with-sql-writer), without Java code.

```java
@Component("tradesWriter")
public class TradesWriter implements ItemWriter<GenericRecord> {

    @Autowired
    private TradeRepository repository;

    @Override
    public void write(Chunk<? extends GenericRecord> chunk) throws Exception {
        List<Trade> trades = chunk.getItems().stream()
            .map(this::toEntity)
            .collect(Collectors.toList());
        repository.saveAll(trades);
    }

    private Trade toEntity(GenericRecord record) {
        Trade trade = new Trade();
        trade.setTradeId(record.getString("tradeId"));
        trade.setQuantity(record.getInteger("quantity"));
        trade.setPrice(record.getBigDecimal("price"));
        return trade;
    }
}
```

Convention: `{sourceName}Writer` (e.g. `tradesWriter`).

### Adding a New Reader Type (framework extension)

To add a new type (e.g. `JSON`, `XML`):

1. Create the model class in `core/model/` (like `RestConfig` / `SoapConfig`)
2. Add it to `SourceConfig`
3. Create the builder in `core/reader/` implementing the reader
4. Add a `case` in `GenericItemReaderFactory`

---

## 6. Spring Batch 6 Best Practices

### Chunk API

```java
// Spring Batch 6
.chunk(chunkSize).transactionManager(transactionManager)

// Deprecated since 6.0, removed in 7.0
.chunk(chunkSize, transactionManager)
```

gsbatch still uses the deprecated form internally: it must be migrated before Spring Batch 7.

### StepScope and CGLIB Proxies

Spring creates CGLIB proxies for `@StepScope` beans. The Step receives the proxy, not the actual instance.

```java
// Correct: inject the proxy, Spring Batch will use it at the right time
@Bean
public Step step(ItemReader<GenericRecord> reader) {
    return stepBuilder.<GenericRecord, GenericRecord>chunk(100).transactionManager(tm)
        .reader(reader)   // proxy passed, late binding
        .build();
}

// Incorrect: calling the bean with null
ItemReader reader = readerBean(null);   // error
```

### ItemStream Lifecycle

Spring Batch automatically calls these methods on readers/writers that implement `ItemStream`:

```
open(ExecutionContext)    → initialization (open file, connect...)
read()                    → repeated reading
update(ExecutionContext)  → checkpoint after each chunk
close()                   → cleanup
```

Never call `afterPropertiesSet()` or these methods manually.

### @JobScope vs @StepScope

| Scope | Lifetime | Possible injection |
|-------|----------|--------------------|
| `@JobScope` | Duration of the job | `jobParameters` via `@Value` |
| `@StepScope` | Duration of one step | `jobParameters` + `stepExecutionContext` |

Readers, processors, and writers must be `@StepScope` to enable late parameter binding.

---

## 7. Tests

Stack: JUnit 5 · Mockito 5 · AssertJ. Mostly unit tests, without a Spring context.

```bash
mvn test                          # all tests
mvn clean verify -P coverage      # with coverage: target/site/jacoco/index.html
```

The `ci` workflow runs them on every pull request. The number of tests and the coverage are not copied here: they would soon be wrong.

| Tests | What they cover |
|-------|-----------------|
| `GenericIngestionJobIntegrationTest` | Full job on H2: CSV and REST, Java and SQL writers, rejects, secondary database |
| `reader/*` | CSV (real files), SQL (H2), REST (mock HTTP server) and SOAP (mock client) readers, pagination, restart |
| `transaction/*` | Writes on two H2 databases |
| `reject/*`, `writer/*`, `tasklet/*`, `processor/*` | Rejects, writing, pre/post-processing, bean resolution |
| `model/*`, `config/*` | Configuration validation, conversions |
| `SourceConfigSchemaTest` | JSON schema, and every YAML example of this documentation |

`OracleCompatibilityTest` runs in the CI on real Oracle 21c and 23ai databases (types, error codes, `MERGE`, reject table). It is skipped without the `GSBATCH_ORACLE_URL` variable. Oracle 19c is not tested by the CI.

---

## 8. Operations

### Launching a Job

```bash
# Environment variable for secrets
export API_KEY_ORDERS=your_api_key_here

# Launch
java -jar backoffice.jar \
  sourceName=trades \
  process_date=2024-01-15
```

### Maven Commands

```bash
# Build and install to local Maven repository
mvn clean install

# Skip tests
mvn clean install -DskipTests

# Production build (enforces no SNAPSHOT dependencies)
mvn install -P prod
```

### Maven Profiles

| Profile | Role |
|---------|------|
| `dev` (default) | Development |
| `prod` | Prohibits SNAPSHOT dependencies |
| `coverage` | JaCoCo report |

### Operational Metrics (Micrometer)

Every reader and writer publishes operational metrics via [Micrometer](https://micrometer.io/),
tagged with `source` (the source name) and `component` (`rest-reader`, `soap-reader`, `sql-writer`, ...):

| Metric | Type | Description |
|--------|------|--------------|
| `gsbatch.reader.items` | counter | Items successfully read |
| `gsbatch.reader.pages` | counter | Pages fetched (REST pagination depth) |
| `gsbatch.reader.calls` | timer | Wall-clock time of one HTTP/SOAP call (including retries) |
| `gsbatch.writer.items` | counter | Rows written |
| `gsbatch.errors` | counter | Errors, tagged additionally with `error` (e.g. `http_call`, `json_extraction`, `soap_call`, `xml_extraction`, `soap_fault`, `invalid_record`, `batch_update`) |
| `gsbatch.retry.attempts` | counter | Retry attempts (not counting the initial try) |

gsbatch never requires Micrometer/Actuator to be configured: if the consuming Spring Boot
application exposes a `MeterRegistry` bean (e.g. via `spring-boot-starter-actuator`), gsbatch
publishes to it automatically. Otherwise it falls back to a private in-memory `SimpleMeterRegistry`,
so metrics wiring can never prevent the application from starting.

```yaml
# application.yml - expose metrics through Actuator/Prometheus if desired
management:
  endpoints:
    web:
      exposure:
        include: prometheus, metrics
```

### Production Deployment Checklist

- [ ] All tests pass
- [ ] Cache configured (Caffeine or Redis)
- [ ] Log level set to INFO
- [ ] Secret environment variables defined
- [ ] YAML configuration files validated
- [ ] SQL or Java writer defined for each source (check with `SourceResolutionDiagnostics`)
- [ ] Destination of rejects chosen if `onError: SKIP`
- [ ] Rollback plan defined

---

## 9. Common Error Troubleshooting

### Debugging Resolution with `SourceResolutionDiagnostics`

Before chasing one of the errors below, `SourceResolutionDiagnostics.describe(sourceName)`
answers "which reader/processor/writer/tasklet will actually run for this
source?" in one call - loading and validating the YAML config exactly as the
job would, then checking the Spring context for each bean the factories would
look up (without instantiating anything new, running SQL, or making network
calls).

```java
@Autowired
SourceResolutionDiagnostics diagnostics;

SourceResolutionReport report = diagnostics.describe("orders");
System.out.println(report.format());
// Source 'orders' (type=SQL):
//   reader:         SQL via SqlGenericItemReaderBuilder
//   processor:      pass-through (identity) - no bean 'ordersProcessor' found
//   writer:         FAIL - no bean named 'ordersWriter' found
//   preprocessing:  disabled (no-op)
//   postprocessing: disabled (no-op)

report.isFullyResolvable(); // false - the missing writer bean is the reason
```

gsbatch does not expose this over HTTP itself (it is a library, not an
application) - wire it into whatever your consumer app already uses, e.g. a
custom Actuator endpoint:

```java
@Component
@Endpoint(id = "gsbatch")
public class GsbatchEndpoint {
    private final SourceResolutionDiagnostics diagnostics;

    public GsbatchEndpoint(SourceResolutionDiagnostics diagnostics) {
        this.diagnostics = diagnostics;
    }

    @ReadOperation
    public SourceResolutionReport describe(@Selector String sourceName) {
        return diagnostics.describe(sourceName);
    }
}
```

### `ReaderNotOpenException`

**Cause:** The reader does not implement `ItemStream` or `open()` was not called.
**Solution:** Use `FlatFileItemReader` (implements `ItemStream`).

### `NullPointerException` in Step

**Cause:** `@StepScope` bean called with `null` instead of injecting the proxy.
**Solution:** Inject the Spring proxy; do not call it directly.

### `No writer found for source '...'`

**Cause:** Business writer missing from the consumer application.
**Solution:** Add a `writer` section to the YAML, or create `@Component("{sourceName}Writer")`.

### `No ingestion configuration found for source '...'`

**Cause:** YAML file missing or incorrectly named.
**Solution:** Check `classpath:ingestion/{sourceName}.yml`.

### `Environment variable not found [...]: ${API_KEY_ORDERS}`

**Cause:** Environment variable not set before launch.
**Solution:** `export API_KEY_ORDERS=your_key_here` before starting the job.

### `Bind variable not found in jobParameters` / `Missing bound parameter`

**Cause:** Job parameter not provided on the command line.
**Solution:** Add `status=NEW` to the job parameters.

### `Failed to extract items from JSON response using path '...'`

**Cause:** `dataPath` does not match the first response, or points to neither an array nor an object. An empty or `null` list is still accepted.
**Solution:**
1. Call the API with `curl` or Postman to see the raw response (gsbatch does not log it)
2. Test the JsonPath on this response
3. Adjust `dataPath` to match the actual structure

### `Cannot convert value '...' to type ...`

**Cause:** The value does not match the column `type`.
**Solution:** Fix the `type`, the `format` of a date or `decimalSeparator` (CSV). To skip and trace such records: `writer.onError: SKIP`.

### `cannot read column '...' (is it returned by the SQL query?)`

**Cause:** A column declared in the YAML is not returned by the query.
**Solution:** Align `columns` with the `SELECT` (name or alias).

### `... would not be transactional`

**Cause:** A secondary database without `transactionManagerBean`, or with that of another database.
**Solution:** See [Writing to a Secondary Database](#writing-to-a-secondary-database).

### HTTP 401 Unauthorized

**Cause:** Invalid or expired API key or token.
**Solution:** Check the environment variable value; regenerate if necessary.

### HTTP 429 Too Many Requests

**Cause:** Rate limit exceeded.
**Solution:**

```yaml
rest:
  pagination:
    pageSize: 50         # reduced from 100
  retry:
    retryDelay: 5000     # increased from 2000ms
```

---

## 10. Roadmap

### Short Term

- Optional typed records (`targetClass`, [#19](https://github.com/makalisio/gsbatch/issues/19))
- Job parameter validation at startup
- Listeners for monitoring (read count, write count, duration)

### Medium Term

- Native JSON and XML reading support
- Native file writer
- Move to the Spring Batch 6 chunk API (the current one is removed in 7.0)
- Partitioning for parallelization
- OAuth2 client credentials support (REST)
- LINK_HEADER pagination support (REST)

### Long Term

- Cloud connectors: S3, Azure Blob, GCS
- Incremental ingestion (CDC)
- Automatic schema detection

---

## 11. Migration

### From 3.0.0 to 3.0.1

- **REST**: if `dataPath` is missing from the first response, or points to a plain value, the job fails. 3.0.0 succeeded with 0 rows and a warning, so a misconfigured source may start failing.
- **SQL**: a `:` inside quotes or a comment is no longer taken for a parameter (`'HH24:MI:SS'`).

### From 2.0 to 3.0

| Topic | Before (2.0) | Now (3.0) | What to do |
|-------|--------------|-----------|------------|
| `DECIMAL` (REST, SOAP) | `Double`, may be rounded | Exact `BigDecimal` | Replace `(Double) record.get("x")` with `record.getBigDecimal("x")` |
| `getInteger()`, `getLong()`, `getDouble()` | `null` if the value is invalid | Exception. `null` = missing or blank | Check the `== null` tests |
| CSV | Everything as `String` | Converted to `type` | Decimal comma: `decimalSeparator: ","`. Raw text: `type: STRING` |
| CSV, blank optional value | Empty string | `null`, except for `STRING` | Check processors and writers |
| SQL, declared column missing from the query | `null` | The job fails | Align `columns` with the `SELECT` |
| SQL, `required` and `defaultValue` | Ignored | Applied | Check the declared values |
| SQL, Oracle `TIMESTAMP` and `CLOB` | Driver types | `java.sql.Timestamp` and `String` | Remove specific conversions |
| `BOOLEAN` | Anything but `true` gave `false` | Only `true` and `false` are accepted | `Y`/`N`, `1`/`0`: use `STRING` |
| Non-compliant JSON (trailing comma...) | Tolerated | The job fails | Fix the API |
| `onError: SKIP` | Skipped any exception | Skips data errors | Throw `InvalidRecordException` to reject a record |
| Writes to a secondary `dataSourceBean` | Not transactional | `transactionManagerBean` required | Add it, and use `MERGE` |

Beware of casts: `(Double) record.get("x")` still compiles, but fails at runtime.

New: [traced rejects](#with-sql-writer) (`RejectHandler`, `JdbcRejectHandler`), `getBigDecimal()`, `getSourcePosition()`, `decimalSeparator`.

### From 1.0 to 2.0

Move to Spring Boot 4, Spring Framework 7 and Spring Batch 6. Breaking change for consumers: Spring Batch moved its item API to `org.springframework.batch.infrastructure.item.*` (and `...infrastructure.repeat.*`), and `Job`, `Step`, `StepContribution`, `JobExecution`, `JobParameters` to `core.job.*` / `core.step.*` / `core.job.parameters.*`. Custom readers, writers and tasklets must update their imports. `spring-retry` is no longer managed by Boot, so it is pinned by gsbatch.

---

## License

This project is distributed under the **Apache License, Version 2.0**.
See the [LICENSE](LICENSE) file for the full text.

Copyright 2026 Makalisio Contributors
