-- Only a definitively rejected intent releases its order slot.
CREATE UNIQUE INDEX uk_payment_order_intent ON payment_order
    ((CASE WHEN status = 'CLOSED' THEN NULL ELSE order_id END));
