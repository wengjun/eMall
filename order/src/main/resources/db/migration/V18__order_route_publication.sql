ALTER TABLE order_route_index ADD COLUMN publish_due_at TIMESTAMP(6) NULL;
CREATE INDEX idx_order_route_due ON order_route_index (publish_due_at, order_id);
