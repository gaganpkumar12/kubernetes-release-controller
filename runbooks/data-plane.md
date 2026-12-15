# Order cell database and recovery

`orders` commits the API acknowledgement and work in one PostgreSQL transaction. The authoritative completion is the fulfillment artifact joined through the order ID. The work marker and artifact commit together after the worker checks the owner, attempt generation, revision, and lease.

## Verify the workflow locally

Run these commands with Java 21, Maven, Python 3, and PostgreSQL client and server tools. If PostgreSQL tools use a separate installation prefix, set `PG_BIN` to its bin directory. Each command creates and cleans up an isolated test database. `DATA_STARTUP_TIMEOUT_S` sets the per-process startup allowance for these native commands. The default is 120 seconds.

```sh
make demo-good
make demo-silent-failure
make test-compat
./scripts/data-local.sh test
```

The deliberate fault is build-time only. `mvn -pl services/orders -am -P sandbox-fault package` leaves its JAR in `services/orders/target/sandbox-fault`. It accepts orders and omits work in the `local`, `kind`, and `sandbox` environments. Keep that image in the sandbox registry. `RELEASE_ENVIRONMENT` declares the runtime environment.

The smoke test reads `fixtures/data/effect.sql` independently of HTTP and saves the acknowledgement, order row count, work count, and artifact count to stdout. The integration suite runs worker claim and completion assertions against PostgreSQL. Its compatibility matrix packages pre-expand artifacts with `-P legacy-schema` and runs them against the expanded schema alongside the regular builds. The legacy orders artifact contains only the V1 migration and runs with Flyway disabled after expand.

## Expand and backfill

1. Use the one-shot orders application with `--spring.profiles.active=migrate --spring.flyway.enabled=true` and the migration owner's credentials. V1 creates the order and fulfillment schemas, V2 adds nullable shipping columns, and V3 adds the repair audit.
2. Grant table-scoped privileges after migration. The runtime roles use distinct credentials, and the API disables automatic Flyway migrations with `SPRING_FLYWAY_ENABLED=false`.

   ```sh
   psql "$MIGRATION_DATABASE_URL" -v orders_role=orders_api -v fulfillment_role=fulfillment_worker -f scripts/data-grants.sql
   ```

3. After expand, roll in the compatible reader and writer. Reverting either process preserves compatibility with rows written by the new process. A legacy fulfillment worker may leave the optional shipping metadata unspecified while preserving the durable fulfillment effect.
4. Run bounded backfill batches. Each updates rows with missing metadata and skips locks held by concurrent transactions. The command is resumable. Repeat after legacy writers retire and check the remaining counts.

   ```sh
   BACKFILL_BATCH_SIZE=1000 ./scripts/data-backfill.sh "$MIGRATION_DATABASE_URL"
   psql "$MIGRATION_DATABASE_URL" -c "
     SELECT 'orders' AS source, count(*) FROM orders.orders WHERE shipping_method IS NULL
     UNION ALL
     SELECT 'fulfillment', count(*) FROM fulfillment.artifact WHERE shipping_method IS NULL"
   ```

5. Contract in a separately reviewed release after the previous writer and worker are retired, both null counts stay at zero, queued work has been verified, and the old-image rollback retention window has ended.

## Repair an accepted order with missing work

Stop exposing the faulty image and identify affected live orders from their admission revision and time range. A repeated order request returns the original acknowledgement. Use a unique operator repair ID and retain it for retries. The repair API uses a separate scoped token and records the configured `REPAIR_ACTOR`, reason, missing original effect, and replacement work ID in the same transaction as enqueuing work.

```sh
curl --fail-with-body -X POST "$DIRECT_ORDERS_URL/internal/repairs/orders/$ORDER_ID" \
  -H "X-Repair-Token: $REPAIR_TOKEN" -H 'Content-Type: application/json' \
  -d "{\"repair_id\":\"$REPAIR_ID\",\"reason\":\"Restore missing fulfillment work after rollback\"}"
psql "$ORDERS_DATABASE_URL" -v order_id="$ORDER_ID" -f fixtures/data/effect.sql
```

Once the worker consumes the replacement, confirm one work row and one fulfillment artifact. Join `orders.repair_event.new_work_id` to `fulfillment.artifact.work_id` to confirm that the new work produced the effect. To list the affected orders, filter `orders.orders` by the bad admission revision, restrict `lane='live'`, and left join both the work and artifact on `order_id`.

Synthetic orders use the reserved `probe-` prefix, authenticated internal routes, and a revision-assigned work lane. The shared artifact table records the lane explicitly. Use the live lane for customer backlogs and throughput figures.
