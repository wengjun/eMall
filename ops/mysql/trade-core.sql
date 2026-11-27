CREATE DATABASE IF NOT EXISTS emall_product CHARACTER SET utf8mb4;
GRANT ALL PRIVILEGES ON emall_product.* TO 'trade'@'%';
CREATE DATABASE IF NOT EXISTS emall_inventory CHARACTER SET utf8mb4;
GRANT ALL PRIVILEGES ON emall_inventory.* TO 'trade'@'%';
CREATE DATABASE IF NOT EXISTS emall_order CHARACTER SET utf8mb4;
GRANT ALL PRIVILEGES ON emall_order.* TO 'trade'@'%';
CREATE DATABASE IF NOT EXISTS emall_payment CHARACTER SET utf8mb4;
GRANT ALL PRIVILEGES ON emall_payment.* TO 'trade'@'%';
