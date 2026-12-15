-- Apply as the migration owner after migrate, with:
-- psql "$DATABASE_URL" -v orders_role=orders_api -v fulfillment_role=fulfillment_worker -f scripts/data-grants.sql
-- Create these login roles and credentials through your secret provisioner first.
BEGIN;
GRANT USAGE ON SCHEMA orders, fulfillment TO :"orders_role", :"fulfillment_role";
GRANT SELECT, INSERT ON orders.orders, orders.fulfillment_work, orders.repair_event TO :"orders_role";
-- FOR NO KEY UPDATE in the repair transaction needs an UPDATE privilege on at least one column.
GRANT UPDATE (shipping_method) ON orders.orders TO :"orders_role";
GRANT SELECT ON fulfillment.artifact TO :"orders_role";
GRANT SELECT ON orders.orders TO :"fulfillment_role";
GRANT SELECT, UPDATE (status, claim_owner, claim_revision, generation, lease_until, completed_at)
    ON orders.fulfillment_work TO :"fulfillment_role";
GRANT SELECT, INSERT ON fulfillment.artifact TO :"fulfillment_role";
COMMIT;
