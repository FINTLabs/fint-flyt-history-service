# FINT Flyt History Service

Spring Boot service that ingests instance-flow events from Kafka, persists them in PostgreSQL, and exposes an internal
HTTP API for querying history, statistics, and manual remediation workflows. It also answers internal HTTP lookups so
other Flyt services can fetch the archive instance ID of earlier instances.

## Highlights

- **Instance-flow timeline API** — Spring MVC controller that serves summaries, paged timelines, and aggregate
statistics for integrations.
- **Kafka ingestion** — consumes every `EventCategory` topic.
- **PostgreSQL persistence & Flyway migrations** — writes events through Spring Data JPA with native SQL projections
tuned for analytics queries.
- **Manual remediation workflows** — guarded endpoints let operators append “manually processed/rejected” or “status
overridden” events after validation.
- **Security & observability baked in** — OAuth2 resource server, fine-grained authorization, Actuator health/metrics,
and Prometheus support out of the box.

## Architecture Overview

C4 diagrams (level 1 to 3) are in [docs/architecture.md](docs/architecture.md).

| Component                                   | Responsibility                                                                                                                  |
| ------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| `HistoryController`                         | Exposes `/api/intern/instance-flow-tracking` endpoints, performs validation, and shapes HTTP responses.                         |
| `AuthorizationService`                      | Intersects requested source applications with the caller’s, from `FlytAccess` in flyt-security-starter.                         |
| `EventService`                              | Central orchestration for saving events, running summary/statistics queries, mapping projections, and fetching latest metadata. |
| `ManualEventCreationService`                | Builds manual events, enforces “latest status must be ERROR,” injects correlation IDs, and persists via `EventService`.         |
| `EventRepository`                           | Spring Data JPA repository with tuned SQL for counts, summaries, integration statistics, and metadata lookups.                  |
| `EventListenerConfiguration`                | Registers one Kafka listener per `EventCategory`, mapping consumer records into `EventEntity` rows (info and error variants).   |
| `ArchiveInstanceIdInternalClientController` | Exposes `/api/intern-klient/archive-instance-id`, which resolves the same archive instance ID over HTTP.                        |

## Instance retries

When `novari.flyt.instance-functionality.enabled=true`, history-service exposes the existing internal retry API:

| Method | Path | Body | Response |
|--------|------|------|----------|
| POST | `/api/intern/handlinger/instanser/{instanceId}/prov-igjen` | None | 200 after send returns; 404 missing instance; 409 latest status missing or not an error for this instance; 500 missing headers or synchronous failure. |
| POST | `/api/intern/handlinger/instanser/prov-igjen/batch` | Array of IDs | 200 after checking each distinct ID and attempting eligible retries; 500 if interrupted. |

Retry requires a stored instance and registration headers. The latest status event for the case must be an
error for the requested instance. Storage events do not affect that status. Each accepted attempt generates
a new correlation ID. For a single retry, HTTP 200 means the Kafka send call returned successfully.
Separate requests can both pass the check before the Kafka listener records that a retry has started.
Synchronous publication failures are stored locally as `INSTANCE_RETRY_REQUEST_ERROR`.
Batches continue with later IDs after individual rejections or failures, have no application-level size limit,
and stop with HTTP 500 if the thread is interrupted.

## HTTP API

Base path: `/api/intern/instance-flow-tracking`

| Method | Path                                                | Description                                                            | Request body / params                                                                                                                | Response                                                                                                                  |
| ------ | --------------------------------------------------- | ---------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------- |
| `GET`  | `/statistics/total`                                 | Overall counts per status for all authorized source applications.      | –                                                                                                                                    | `200 OK` with `InstanceStatisticsProjection`.                                                                             |
| `GET`  | `/statistics/integrations`                          | Returns a `Slice` of per-integration stats.                            | Query params from `IntegrationStatisticsFilter` plus `page`, `size`, `sort`.                                                         | `200 OK` slice; empty slice when caller lacks access.                                                                     |
| `GET`  | `/summariesTotalCount`                              | Total number of instance summaries matching the filter.                | `InstanceFlowSummariesFilter` query params (see below).                                                                              | `200 OK` with count; `400` for invalid filters.                                                                           |
| `GET`  | `/summaries`                                        | Retrieves up to `size` latest summaries matching the filter.           | Same filter params + required `size`.                                                                                                | `200 OK` with array of `InstanceFlowSummary`; `400` for invalid filters.                                                  |
| `GET`  | `/events`                                           | Paged timeline for a specific source application aggregate instance.   | Required query params: `sourceApplicationId`, `sourceApplicationIntegrationId`, `sourceApplicationInstanceId`, plus pageable params. | `200 OK` with `Page<Event>`; `403` if unauthorized.                                                                       |
| `POST` | `/events/instance-manually-processed`               | Appends a manual “processed” event and stores the provided archive ID. | JSON body below.                                                                                                                     | `200 OK` with created event, `400` for an invalid body, `404` if no previous event, `409` if latest status isn’t `ERROR`. |
| `POST` | `/events/instance-manually-rejected`                | Marks the instance as manually rejected.                               | JSON body below.                                                                                                                     | Same statuses as above.                                                                                                   |
| `POST` | `/events/instance-status-overridden-as-transferred` | Overrides the latest status to transferred.                            | JSON body below.                                                                                                                     | Same statuses as above.                                                                                                   |

`InstanceFlowSummariesFilter` parameters:

- `time.offset.hours`, `time.offset.minutes`, `time.currentPeriod`, or `time.manual.min/max` (ISO date-time) — only one
time filter type can be active.
- `sourceApplicationIds`, `sourceApplicationIntegrationIds`, `sourceApplicationInstanceIds`, `integrationIds` —
multi-value query params.
- `statuses`, `latestStatusEvents`, `storageStatuses`, `associatedEvents` — enums matching `InstanceStatus`,
`EventCategory`, and `InstanceStorageStatus`.
- `destinationIds` — filter by full archive instance IDs or the case number before `-[` (e.g. `20/07308` matches `20/07308-[18]`).
- Custom validators ensure only one status filter (either `statuses` or `latestStatusEvents`) and that manual time
windows have `min <= max`.

Manual action payloads:

```json
{
  "sourceApplicationId": 123,
  "sourceApplicationIntegrationId": "integration-42",
  "sourceApplicationInstanceId": "instance-007",
  "archiveInstanceId": "ark-abc-123",
  "comment": "Confirmed with the case handler."
}
```

`archiveInstanceId` is only required for manually processed events.

`comment` is optional on all three manual actions and has no fixed character limit. The service trims leading and
trailing whitespace and stores omitted, `null`, empty and whitespace-only comments as `null`. The created event
and the history return the comment recorded on the event. A summary returns the comment from the event that sets
its current status.

Errors are ProblemDetail (`application/problem+json`). Invalid filters and payloads give 400 with one
`{ field, message }` entry per error in `errors`; the rejected value is not sent back. `field` is missing for a
constraint on the whole filter.

### Internal client API

`GET /api/intern-klient/archive-instance-id` returns the latest archive instance ID as plain text, or `404` if the
instance has none. Query parameters: `sourceApplicationId` and `sourceApplicationInstanceId` (required),
`sourceApplicationIntegrationId` (optional).

Only tokens from `fint-flyt-authorization-oauth2-client` are accepted. It is the shared client for internal calls
between FLYT services, because namerator does not create new NAM clients. The endpoint replaces the
`archive-instance-id` request/reply topic. Until digisak-gateway and vigo-gateway use it, a legacy listener
(`history/legacy`) still answers that topic; FFS-2400 removes it.

### OpenAPI Documentation

Swagger UI and the generated OpenAPI specification are available only through direct service access, such as a
Kubernetes port-forward. Their paths sit outside the external ingress route for `/api/intern/instance-flow-tracking`:

- Swagger UI: `/swagger-ui.html`
- OpenAPI JSON: `/v3/api-docs`
- OpenAPI YAML: `/v3/api-docs.yaml`

For the FINTLabs beta deployment:

```shell
kubectl -n fintlabs-no port-forward service/fint-flyt-history-service 8080:8080
```

Swagger UI is then available at `http://localhost:8080/beta/fintlabs-no/swagger-ui.html`, and OpenAPI JSON at
`http://localhost:8080/beta/fintlabs-no/v3/api-docs`.

## Kafka Integration

- Event ingestion: EventListenerConfiguration registers a listener per EventCategory. INFO events persist headers, timestamps, and application IDs; ERROR events also persist the attached ErrorCollection.
- Operational defaults: Listeners reuse the shared ListenerConfiguration defaults (auto group ID, bounded poll sizes) and use ErrorHandlerFactory with “no retries, skip failed records.”

## Scheduled Tasks

`StatisticsMetricsPublisher` refreshes Prometheus statistics metrics on a fixed delay
(`novari.flyt.history-service.metrics.refresh-ms`, default `60000` ms).

`ScheduledErrorScrubService` runs daily after an initial 2 minutes delay and scrubs old, unscrubbed events in batches.
Scrubbing clears error argument values and retains manual status comments on their original events in the history.
`InstanceCleanupService` runs 30 seconds after startup and then every 24 hours when the instance functionality flag
is enabled. It deletes root instances older than the shared `novari.flyt.history-service.retention.time-to-keep-in-days`.
Both jobs default to 60 days, using event timestamps for scrubbing and instance creation timestamps for cleanup.

## Configuration

The service layers Spring profiles (flyt-kafka, flyt-logging, flyt-authorization-client, flyt-postgres) and exposes these key properties:

| Property                                                                          | Description                                                                                                              |
|-----------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------|
| fint.application-id                                                               | Identifier included in events created by this service (default fint-flyt-history-service).                               |
| novari.flyt.history-service.kafka.topic.instance-processing-events-retention-time | Retention for instance-processing event topics (default 4d).                                                             |
| novari.flyt.history-service.kafka.legacy-error-topic-listeners-enabled            | Enables listeners for the five legacy error topics (default true).                                                       |
| novari.flyt.history-service.retention.time-to-keep-in-days                        | Days to keep stored instances and error details before scheduled cleanup.                                                |
| novari.flyt.history-service.retention.scrub-batch-size                            | Maximum number of events scrubbed per database transaction.                                                              |
| novari.flyt.instance-functionality.enabled                                        | Enables instance registration, retry and cleanup (default true). Deletion after dispatch always runs.                    |
| novari.flyt.instance.database.schema                                              | Instance schema override; derived from the database user when empty.                                                     |
| fint.database.url, fint.database.username, fint.database.password                 | PostgreSQL JDBC connection supplied via secrets/environment.                                                             |
| spring.kafka.bootstrap-servers                                                    | Kafka cluster endpoint; application-local-staging.yaml defaults to localhost:9092.                                       |
| spring.security.oauth2.resourceserver.jwt.issuer-uri                              | Authority used for JWT validation.                                                                                       |
| fint.flyt.authorization.sso.client-id / client-secret                             | OAuth2 client credentials for authorization-service. The client ID is also the only one allowed on `/api/intern-klient`. |
| novari.flyt.security.user.audience                                                | `aud` of FLYT user tokens, from secret `fint-flyt-auth-forward-sso`. Turns on `/api/intern/**`.                          |
| novari.flyt.security.tenant.additional-org-ids                                    | Extra tenant organizations (afk, bfk and ofk: `viken.no,frid-iks.no`).                                                   |
| server.max-http-request-header-size                                               | Raised to 40KB to handle large JWTs.                                                                                     |
| spring.jackson.time-zone                                                          | Forces JSON serialization to UTC.                                                                                        |

Secrets referenced in the base Kustomize manifests must include DB credentials and OAuth client metadata.

## Running Locally

Prerequisites: Java 25+, Gradle wrapper (bundled), and Docker.

1. Start Postgres on localhost:5436 and Kafka on localhost:9092: `docker compose up -d`
2. Export SPRING_PROFILES_ACTIVE=local-staging to pick up application-local-staging.yaml.
   The profile sets the instance schema to `fintlabs_no_instance`, which Docker creates empty. With the
   functionality flag enabled by default, startup runs its Flyway migrations before JPA. If the flag is
   explicitly disabled, dispatched deletion still requires existing instance tables.

Add `--profile tools` to also start Kafdrop on http://localhost:19000. Kafka topics and the database are empty on every start.

Useful commands:

./gradlew clean build                  # compile + unit tests
./gradlew bootRun                      # run Spring MVC app with local profiles
./gradlew test                         # run default test suite
./gradlew performanceTest              # run tests tagged @Tag("performance")

## Instance registration

History-service registers received instances. `novari.flyt.instance-functionality.enabled` (default `true`) turns
registration, retry and scheduled instance cleanup on.

- `InstanceReceivedEventConsumerConfiguration` owns the `instance-received` topic configuration
  (one partition, configured processing-event retention, normal cleanup), and consumes it with a container from
  Spring Boot's factory, in its own consumer group (`<application-id>-instance-received`).
- `instance_received_offset` holds `next_offset` per topic and partition, and it decides where
  consumption starts. `InstanceReceivedPositions` seeks to `next_offset` on every assignment.
  - Once the consumer reads from `next_offset`, the next record it gets is processed, also when
    Kafka offsets have gaps, for example after transaction markers.
  - If the seek at assignment failed, the consumer starts at its committed Kafka offset. A record
    ahead of `next_offset` then moves the consumer back to `next_offset` first.
  - A record behind the position has already been processed and is ignored.
  - Without a readable row nothing is processed. The record is retried until the row exists.
  - `cluster_id` and `topic_id` are not used.
- For each record, `InstanceRegistrationService`:
  1. saves the instance graph
  2. publishes `instance-registered` and waits for the broker acknowledgement
  3. sets `next_offset = offset + 1`

  The position is written last, so it never gets ahead of processing. A retry of the same record
  reuses the saved instance and does not send again once the send has succeeded.
- A record without usable instance flow headers is logged and skipped without history, because
  history cannot be stored without headers.
- A missing payload or invalid input (a key over 255 characters, a null character, or a JSON `null`
  where text or an object is expected) is stored as one `INSTANCE_REGISTRATION_ERROR` together with
  the position, in one transaction.
- Every other failure in the listener is retried every 10 seconds without limit, and no record is
  skipped. The partition waits until the cause is fixed.
- The listener reads the payload as a string. JSON that is readable but does not fit, such as a JSON
  `null` where text is expected, is invalid input. A payload that is not valid JSON at all is retried
  every 10 seconds like other failures, so the partition is blocked until the record is skipped by
  hand (see [Malformed records and topic recreation](#malformed-records-and-topic-recreation)).
- The `INSTANCE_REGISTERED` history event comes from the ordinary `instance-registered` listener.
- Process death between saving, sending and writing the position can leave an instance without
  an event and create another instance on replay. Death after sending, an ambiguous acknowledgement
  failure, or takeover by another process can also duplicate publications. In-memory retry state
  does not provide a durable exactly-once guarantee.

### Instance schema

The instance tables are in their own schema in the same database. The schema is named after
fint-flyt-instance-service, which owned the tables before history-service took them over. The JPA naming
strategy qualifies them explicitly, because `search_path` is unreliable behind PgBouncer. The
schema is derived from the database user: `<tenant>_fint_flyt_history_service_db` becomes
`<tenant>_fint_flyt_instance_service_db`. `novari.flyt.instance.database.schema` overrides this,
for local runs and tests. Checkpoint SQL qualifies the history schema from
`spring.datasource.hikari.schema`; other history persistence uses the configured default schema.

Flyway runs both migration histories before JPA starts, using the same datasource:

- `db/migration` manages the history schema.
- `db/instance-migration` manages the instance schema and its own `flyway_schema_history`. V1–V4 come from
  fint-flyt-instance-service and are validated, not replayed.

The database role needs `USAGE` on the instance schema, `SELECT`, `INSERT`, `UPDATE` and `DELETE` on its tables,
access to its sequences and Flyway history, and ownership rights for DDL (for example membership of the owner
role). `GRANT ALL` on tables alone does not permit `ALTER TABLE`.

### Malformed records and topic recreation

- To skip a record that cannot be deserialized:
  1. Stop history-service for the affected organisation and wait for its work to finish. Changing
     `next_offset` while it runs has no effect, because the position is read at partition assignment.
  2. Find the offset in the log and inspect the record.
  3. If it is to be skipped, set `next_offset` to that offset + 1 for the partition.
  4. The `INSTANCE_RECEIVED` history listener reads the same topic in the default group. If it is
     blocked by the same record, reset only that topic partition in the default group to the same
     value. Coordinate inactivity of the shared group before `kafka-consumer-groups --reset-offsets`.
  5. Start history-service again.
- If the topic is recreated, delete the rows and insert new ones before the service starts again.
  Otherwise an old `next_offset` that is still inside the new topic skips records.

## Instance deletion and cleanup

Deletion after `instance-dispatched` runs regardless of the instance functionality flag. The ordinary history
listener for `instance-dispatched` records the event and then deletes the instance, in the default group. The flag
enables scheduled cleanup of old root instances.
Deletion locks the root row, commits the complete instance graph and then publishes `instance-deleted`
asynchronously with the original flow headers, no key and a null payload. The ordinary history listener records
the event.

If two attempts delete the same instance, the second waits for the row lock, finds nothing and publishes nothing.

A failed dispatch record is tried once and then logged and skipped (`DefaultErrorHandler(FixedBackOff(0, 0))`). A
failed delete leaves an instance for the scheduled cleanup job, so the partition can continue. If deletion succeeds
but publishing fails, the deletion event can be lost; cleanup cannot recreate it after the instance has been
removed.

Cleanup uses the latest registration headers from local history. If they are missing, it deletes the instance
and logs a warning without publishing an event. A failed candidate does not stop later candidates.
Both instance cleanup and error-detail scrubbing use the shared retention setting, which defaults to 60 days.

## Deployment

- kustomize/base/ holds shared Flyt resources (Application, secrets, config maps, DB connection).
- kustomize/overlays/<org>/<env>/ contains per-organization/environment patches (namespace, Kafka topics, OAuth issuers, DB secrets).
- kustomize/templates/ stores overlay templates; regenerate overlays after edits with script/render-overlay.sh, which emits kustomization.yaml files in-place.
- Overlays still set `NOVARI_FLYT_INSTANCE_DATABASE_SCHEMA`, which overrides the derived instance schema with the same value.
- Validate overlays locally with `kustomize build kustomize/overlays/<org>/<env>`; deploying them is a separate step.

## Security

- Runs as an OAuth2 resource server (JWT) with flyt-security-starter. `/api/intern/**` takes FLYT user tokens (`aud` is `novari.flyt.security.user.audience`), and `/api/intern-klient/**` only the shared internal client.
- AuthorizationService uses `FlytAccess`, one call to authorization-service per request, before returning data or executing manual actions. A retry is checked against the source application of the stored instance (FFS-2431). Unfiltered lists first obtain distinct candidates from the event database.
- Manual event endpoints validate payloads, re-check authorization, ensure the latest status is ERROR, and return 404/400 for inconsistent histories.

## Observability & Operations

- Actuator liveness at `/actuator/health/liveness` and readiness at `/actuator/health/readiness`. Kafka health is not included in fint-kafka-starter 1.0. Prometheus metrics are exposed at `/actuator/prometheus`.
- Custom statistics metrics are published for Grafana dashboards (see Metrics section below).
- Logs follow Spring defaults; Kafka consumers attach origin app IDs for traceability.
- Event table indexes (timestamp, composite source application keys) keep summary queries fast; Flyway migrations (src/main/resources/db/migration) manage schema evolution.

## Metrics

The service publishes the same statistics data from the HTTP API as Prometheus gauges for Grafana dashboards.

Metrics:

- `flyt_history_instance_count` — total counts by status (tags: `status`)
- `flyt_history_integration_count` — counts by source application, integration, and status (tags: `sourceapplication_id`, `integration_id`, `status`)
- `flyt_history_source_application_count` — counts by source application and status
  (tags: `org_id`, `sourceapplication_id`, `status`)

Status tag values: `total`, `in_progress`, `transferred`, `aborted`, `failed`.
When no integration data exists yet, `flyt_history_integration_count` is published with
`integration_id="__none__"` and zero values so dashboards can discover the metric immediately.
When no source-application data exists yet, `flyt_history_source_application_count` is published with
`sourceapplication_id="__none__"` and zero values so dashboards can discover the metric immediately.

Scrape endpoint: `/actuator/prometheus`

Refresh interval: `novari.flyt.history-service.metrics.refresh-ms` (default `60000`).

## Development Tips

- When adding a new EventCategory, decide whether Kafka should auto-create a listener (createKafkaListener=true) and update downstream categorization logic.
- Filter DTOs are validated via custom annotations (OnlyOneStatusFilter, OnlyOneTimeFilterType); extend validators when you add new filter types.
- Put `@Valid` on new request bodies and filters; `GlobalExceptionHandler` turns violations into 400 with `errors`.
- Use performanceTest task for heavier queries to avoid mixing them with the default test suite.

## Dependency Locking

The build uses [Gradle dependency locking](https://docs.gradle.org/current/userguide/dependency_locking.html), so every build resolves exactly the same direct and transitive versions. The locked versions live in the committed `gradle.lockfile` files. A pull request therefore shows every transitive version change it causes. Gradle plugins are not locked, because Dependabot only updates `gradle.lockfile`; their versions are pinned in the `plugins` block instead.

**Automatic (Dependabot):** Dependabot updates the lockfiles in its own pull requests, so no manual step is needed. If two Dependabot pull requests conflict in a lockfile, Dependabot rebases the remaining one after the first is merged. If it does not, comment `@dependabot recreate` on the pull request.

**Manual:** Any change you make by hand that affects dependency resolution requires regenerating the lockfiles. That covers versions, `extra[...]` properties, constraints, and adding or removing a dependency:

```bash
./gradlew dependencies --write-locks
```

Commit the updated lockfiles together with the change. If you forget, the build fails both locally and in CI with an error saying the resolved version "is not part of the dependency lock state".

## Contributing

1. Create a feature branch.
2. Run ./gradlew test (and performanceTest if applicable) before opening a PR.
3. If you touch Kustomize overlays or templates, rerun script/render-overlay.sh and commit the generated changes.
4. Describe any new filters, Kafka topics, or manual actions in this README to keep operators aligned.

FINT Flyt History Service is maintained by the FINT Flyt team. Reach out via the internal Slack channel or open an issue in this repository with questions or enhancement ideas.
