SET LOCAL lock_timeout = '3s';
ALTER TABLE orders.orders ADD COLUMN shipping_method varchar(16);
ALTER TABLE fulfillment.artifact ADD COLUMN shipping_method varchar(16);
