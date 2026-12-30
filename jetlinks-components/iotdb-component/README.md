# JetLinks Apache IoTDB component

This module stores JetLinks thing data (device properties, events and logs) and generic time series in Apache IoTDB 2.0.x. Both IoTDB data models are supported; choose one with `iotdb.model`:

| `iotdb.model` | Layout | When to use |
| --- | --- | --- |
| `table` (default) | One table per metric in database `iotdb.database`. | SQL access with the IoTDB Table dialect. |
| `tree` | One path per metric under `root.{iotdb.database}`. | Existing Tree model deployments and tooling. |

Two thing data strategies are registered for either model and can be selected per product: `iotdb-row` (row mode, one row per property value) and `iotdb-column` (column mode, one row per report). The generic `TimeSeriesManager` is registered as the primary one, so platform time series (logs, gateway monitor, device metrics, ...) are stored in IoTDB as well.

## Configuration

```yaml
iotdb:
  enabled: true
  model: table          # table | tree
  database: jetlinks    # Tree model: a single node, stored as root.jetlinks
  node-urls:
    - 127.0.0.1:6667
  username: ${IOTDB_USERNAME}
  password: ${IOTDB_PASSWORD}
  max-size: 16
  query-timeout-in-ms: 10000
  fetch-size: 1000
  connection-timeout-in-ms: 5000
  write-batch-size: 1000
  time-series:
    enabled: true
  things-data:
    enabled: true
```

`iotdb.enabled` controls the client and connection pool. The `time-series` and `things-data` switches independently register the generic time-series manager and the two thing-data repository strategies. The default standalone application configuration keeps IoTDB disabled. To store device data in IoTDB by default, also set `jetlinks.device.storage.default-policy` to `iotdb-row` or `iotdb-column`.

Changing `iotdb.model` does not migrate data: products keep their strategy id, but read from the newly selected model.

## Data layout

### Table model

- Each metric is a table in `iotdb.database`. Metric and column names are reversibly hex-encoded (`m_…`, `c_…`) before DDL and SQL, so case-sensitive or punctuation-heavy JetLinks identifiers remain distinct under IoTDB's case-insensitive table identifiers.
- TAG columns: the thing id (e.g. `deviceId`), plus the property id for row-mode property data. Everything else, including the unique row `id`, is a FIELD, so the number of IoTDB devices grows with things and properties, not with rows.
- Time buckets use `date_bin` aligned to the start of the requested range, so buckets follow the same calendar boundaries as JetLinks (local days, months, ...).

### Tree model

- Column mode properties: `root.{database}.{metric}.{thingId}` is one aligned device per thing; each property is a measurement.
- Row mode properties: `root.{database}.{metric}.{thingId}.{property}`; `value`, `numberValue`, ... are measurements.
- Path nodes keep the original ids (quoted with backticks), so `SELECT * FROM root.jetlinks.\`properties_demo\`.\`sensor-1\` ALIGN BY DEVICE` reads one device directly.
- Measurements are created by IoTDB on the first write, with the types from the thing metadata. The server must allow automatic schema creation (`enable_auto_create_schema`, enabled by default).
- Thing id and property id filters are translated to paths, so they support `eq` and `in` combined with AND. Other operators or OR on these columns are rejected with `UnsupportedOperationException`. Filters on other columns go to WHERE.
- Aggregations across things use `GROUP BY LEVEL`. With value filters, each device is aggregated separately and the results are merged in JetLinks, because a WHERE on a measurement is evaluated over all matched series together otherwise. `DISTINCT_COUNT` is not available for thing data; the generic time series compute it, and grouping by a column value, in memory.

### Rows in the same millisecond

IoTDB keeps one row per device and timestamp. Property data of one thing and property at the same time is the same point, so the later write wins. Logs, events and generic time series can legitimately have several rows per millisecond; for them a small row sequence (`_seq`: 0, 1, 2, ... per millisecond) is added as a TAG (Table model) or as the last path node (Tree model). The sequence is tracked per writer process, so rows written by different cluster nodes in the same millisecond can still overwrite each other.

## Local server

Start the pinned single-node server from this module:

```shell
docker compose up -d
docker compose logs -f iotdb
```

The Compose service exposes the native RPC port `6667` and stores data in a named volume. Set `IOTDB_ENDPOINT=127.0.0.1:6667` for an application running on the host.

## Build and tests

Run the module tests with its reactor dependencies from the repository root:

```shell
mvn -pl jetlinks-components/iotdb-component -am test
```

The unit tests cover SQL identifier/literal handling, Tree path and query translation, query filters/pagination and auto-configuration. Native session and end-to-end checks for both models run when `IOTDB_TEST_ENDPOINT`, `IOTDB_TEST_USERNAME`, and `IOTDB_TEST_PASSWORD` are set:

```shell
IOTDB_TEST_ENDPOINT=127.0.0.1:6667 \
IOTDB_TEST_USERNAME=<username> \
IOTDB_TEST_PASSWORD=<password> \
mvn -pl jetlinks-components/iotdb-component -am -Djacoco.skip=true \
  -Dtest='IoTDB*NativeIntegrationTest' -Dsurefire.failIfNoSpecifiedTests=false test
```

The native tests create a uniquely named database per test and drop that database after checking the stored data.
