CREATE USER IF NOT EXISTS 'seatwise_app'@'%' IDENTIFIED BY 'seatwise_app';
CREATE USER IF NOT EXISTS 'seatwise_ro'@'%' IDENTIFIED BY 'seatwise_ro';
GRANT ALL PRIVILEGES ON seatwise.* TO 'seatwise_app'@'%';
