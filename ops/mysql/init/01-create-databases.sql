CREATE DATABASE IF NOT EXISTS emall_product CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_inventory CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_order CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_payment CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS emall_routing CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

-- Local-only service-scoped migration principals mirror the production privilege boundary.
CREATE USER IF NOT EXISTS 'product_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX ON `emall\_product`.* TO 'product_migration'@'%';
CREATE USER IF NOT EXISTS 'inventory_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX, CREATE TEMPORARY TABLES ON `emall\_inventory`.* TO 'inventory_migration'@'%';
CREATE USER IF NOT EXISTS 'order_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX ON `emall\_order`.* TO 'order_migration'@'%';
CREATE USER IF NOT EXISTS 'payment_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX ON `emall\_payment`.* TO 'payment_migration'@'%';
CREATE USER IF NOT EXISTS 'routing_migration'@'%' IDENTIFIED BY 'local-migration-only';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX ON `emall\_routing`.* TO 'routing_migration'@'%';
