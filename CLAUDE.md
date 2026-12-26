# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Test Commands

```bash
# Build and install to local Maven repo
mvn clean install

# Skip tests
mvn clean install -DskipTests

# Run tests
mvn test

# Run with coverage report (output: target/site/jacoco/index.html)
mvn clean verify -P coverage

# Production build (enforces no SNAPSHOT dependencies)
mvn install -P prod
```

## Releases

Releases are tag-driven: pushing a `vX.Y.Z` tag triggers `.github/workflows/release.yml`,
which injects the version from the tag (`versions:set`), runs `mvn verify`, and publishes
to GitHub Packages (`maven.pkg.github.com/makalisio/gsbatch`). The pom keeps a `-SNAPSHOT`
development version between releases — no version-bump commit is needed to release.
Consumers either add the GitHub Packages repository (authenticated, even for public
packages) or build from the tag with `mvn install`.

The test suite lives in `src/test/` — unit tests (JUnit 5 + Mockito 5 + AssertJ, no Spring context) plus `GenericIngestionJobIntegrationTest` (`@SpringBatchTest` + H2): a real end-to-end launch of `genericIngestionJob` covering the CSV reader, both writer resolution paths (convention bean and `writer.type=SQL`), and the ItemStream lifecycle through the step-scoped proxies.

## Architecture Overview

**gsbatch** is a Spring Batch 6 / Spring Boot 4 framework library (JAR, not executable) for configuration-driven data ingestion. Consumers depend on it and provide their own Spring Boot app and YAML source configs.

### Execution Flow

```
JobParameters (sourceName, jobParameters)
  → YamlSourceConfigLoader.load(sourceName)   // loads classpath:ingestion/{sourceName}.yml
  → GenericIngestionJob (3 steps):
      1. genericPreprocessingStep  (@JobScope) → GenericTasklet (SQL or Java bean)
      2. genericIngestionStep      (@JobScope) → Reader → Processor → Writer (all @StepScope)
      3. genericPostprocessingStep (@JobScope) → GenericTasklet (SQL or Java bean)
```

### Reader Factory

`GenericItemReaderFactory` dispatches on `SourceConfig.type`:

| Type | Builder | Returns |
|------|---------|---------|
| `CSV` | `CsvGenericItemReaderBuilder` | `FlatFileItemReader<GenericRecord>` |
| `SQL` | `SqlGenericItemReaderBuilder` | `JdbcCursorItemReader<GenericRecord>` |
| `REST` | `RestGenericItemReaderBuilder` | `RestGenericItemReader` |
| `SOAP` | `SoapGenericItemReaderBuilder` | `SoapGenericItemReader` |

### Writer Resolution (GenericItemWriterFactory)

1. `writer.type=SQL` in YAML → `SqlGenericItemWriter` (loads SQL file, binds the GenericRecord fields only)
2. `writer.type=JAVA` in YAML → looks up `writer.beanName` Spring bean
3. No writer config → looks up `{sourceName}Writer` bean (convention, **required**)

The resolved writer is wrapped in `DelegatingItemStreamWriter` and the step-scoped bean is
declared as `ItemStreamWriter`: Spring Batch auto-registers it as a stream, so a consumer
writer implementing `ItemStream` receives `open()`/`update()`/`close()`. (With a plain
`ItemWriter` bean type the scoped proxy would hide `ItemStream` and the callbacks would
silently never fire.)

### Processor Resolution (GenericItemProcessorFactory)

- Looks for `{sourceName}Processor` bean → uses it if found
- Otherwise → identity/pass-through (processor is always optional)

### Secondary database (`dataSourceBean` + `transactionManagerBean`)

- The step transaction only covers the primary database: `SecondaryTransaction` runs writer and pre/post-processing writes in a transaction of the secondary one
- It commits before the step transaction (at-least-once, no XA): never swap this order, it would lose chunks
- A secondary `dataSourceBean` without a matching `transactionManagerBean` fails the job before its first step

### Rejects (`writer.onError=SKIP`)

- `DataErrorSkipPolicy` skips data errors only (`InvalidRecordException`, CSV parsing, validation, integrity violations); anything else fails the job
- `RejectSkipListener` passes each reject to the `RejectHandler` bean: `JdbcRejectHandler` (opt-in, table in `schema/gsbatch-reject*.sql`), `LoggingRejectHandler` by default
- Never store or log the record content in a provided handler

### Pre/Post Processing (GenericTasklet)

- `type=SQL` → loads SQL from file, binds `jobParameters`, executes
- `type=JAVA` → looks up the `beanName` bean (required)
- `enabled=false` or absent → no-op

### Key Models

- **`GenericRecord`** — flexible key-value container carrying a single row across all steps. Type-safe accessors: `getString()`, `getInteger()`, `getDouble()`, `getLong()`, `getBigDecimal()` (amounts and prices: exact). Numeric accessors return `null` only for a missing or blank value and throw on an invalid one.
- **`SourceConfig`** — YAML root model; loaded and cached via `@Cacheable("sourceConfigs")`.
- **`ColumnConfig`** — per-column metadata: `type`, `format`, `jsonPath` (REST), `xpath` (SOAP), `required`, `defaultValue`.
- **`RestConfig`** — REST-specific: URL, method, auth (NONE/API_KEY/BEARER/OAUTH2), pagination strategy (PAGE_SIZE/OFFSET_LIMIT/CURSOR/LINK_HEADER), JsonPath data extraction, retry.
- **`SoapConfig`** — SOAP-specific: endpoint, SOAPAction, SOAP version (1.1/1.2), inline XML request template, auth (NONE/BASIC/WS_SECURITY/CUSTOM_HEADER), XPath data extraction.

### @JobScope vs @StepScope

- `@JobScope` — bean lives for the duration of the job; can inject `jobParameters` via `@Value("#{jobParameters['key']}")`.
- `@StepScope` — bean lives for one step; can additionally inject `stepExecutionContext`. Required for readers/processors/writers to enable late binding.

### Variable Resolution Pattern

Both REST and SOAP readers support two substitution mechanisms in URLs, SQL, and request templates:
- **Bind variables** `:paramName` — resolved from `jobParameters` (SOAP template: from `soap.requestParams`; SQL writer: from the record)
- **Environment variables** `${VAR_NAME}` — resolved from system environment (not in SQL files)

### SQL File Loading

`SqlFileLoader` resolves paths in order:
1. Absolute path
2. `classpath:` prefix
3. File system relative path

## Maven Profiles

| Profile | Purpose |
|---------|---------|
| `dev` (default) | Development |
| `prod` | Enforces no SNAPSHOT dependencies |
| `coverage` | JaCoCo code coverage |

## License

Apache License, Version 2.0. See `LICENSE` and `NOTICE` at the repository root.
Every Java source file carries the standard Apache 2.0 header comment.

## Documentation

- `README-fr.md` — documentation complète en français
- `README-en.md` — full documentation in English
- Keep both in sync. `SourceConfigSchemaTest` validates their YAML examples

## Adding a New Source Type

To add a new reader type (e.g., `JSON`, `XML`):
1. Add a new model class in `core/model/` (like `RestConfig`/`SoapConfig`)
2. Add it to `SourceConfig`
3. Create a builder in `core/reader/` implementing the reader
4. Add a case in `GenericItemReaderFactory`