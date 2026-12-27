-- 已有数据库升级脚本，可重复执行。
USE `smartlife`;

CREATE TABLE IF NOT EXISTS `tb_order_submit_request` (
    `user_id`         bigint NOT NULL,
    `request_id`      varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `request_hash`    char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `status`          varchar(20) NOT NULL,
    `attempt`         bigint NOT NULL DEFAULT 1,
    `lease_until`     datetime(6) DEFAULT NULL,
    `order_id`        bigint DEFAULT NULL,
    `failure_message` varchar(255) DEFAULT NULL,
    PRIMARY KEY (`user_id`, `request_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '外卖下单幂等记录';
