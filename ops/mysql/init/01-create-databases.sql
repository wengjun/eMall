CREATE DATABASE IF NOT EXISTS emall_user CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_product CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_inventory CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_order CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_payment CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_identity CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_risk CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_routing CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

-- Local-only service-scoped migration principals mirror the production privilege boundary.
CREATE USER IF NOT EXISTS 'user_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT ALL PRIVILEGES ON emall_user.* TO 'user_migration'@'%';
CREATE USER IF NOT EXISTS 'product_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT ALL PRIVILEGES ON emall_product.* TO 'product_migration'@'%';
CREATE USER IF NOT EXISTS 'inventory_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT ALL PRIVILEGES ON emall_inventory.* TO 'inventory_migration'@'%';
CREATE USER IF NOT EXISTS 'order_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT ALL PRIVILEGES ON emall_order.* TO 'order_migration'@'%';
CREATE USER IF NOT EXISTS 'payment_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT ALL PRIVILEGES ON emall_payment.* TO 'payment_migration'@'%';
CREATE USER IF NOT EXISTS 'identity_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT ALL PRIVILEGES ON emall_identity.* TO 'identity_migration'@'%';
CREATE USER IF NOT EXISTS 'risk_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT ALL PRIVILEGES ON emall_risk.* TO 'risk_migration'@'%';
CREATE USER IF NOT EXISTS 'routing_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT ALL PRIVILEGES ON emall_routing.* TO 'routing_migration'@'%';
