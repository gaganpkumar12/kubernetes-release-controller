SELECT json_build_object(
    'orders', (SELECT count(*) FROM orders.orders WHERE order_id = :'order_id'),
    'work', (SELECT count(*) FROM orders.fulfillment_work WHERE order_id = :'order_id'),
    'effects', (SELECT count(*) FROM fulfillment.artifact WHERE order_id = :'order_id'),
    'worker_revision', (SELECT revision FROM fulfillment.artifact WHERE order_id = :'order_id'),
    'completed_at', (SELECT completed_at FROM fulfillment.artifact WHERE order_id = :'order_id')
);
