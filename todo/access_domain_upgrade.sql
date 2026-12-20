-- 仅升级表结构，不回填任何历史记录。MySQL 8 现有库在发布后端前执行。先备份，在低峰运行。
-- 按列名和索引前缀检查，已存在的跳过。不会删除原有索引或改写访问记录。
SELECT DATABASE() AS target_database, VERSION() AS mysql_version;
SET @add_host = IF(EXISTS(
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'access_log' AND column_name = 'site_host'
), NULL, 'ADD COLUMN site_host VARCHAR(253) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL COMMENT ''访问页面主机名''');

SET @add_domain_id = IF(EXISTS(
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'access_log' AND column_name = 'domain_id'
), NULL, 'ADD COLUMN domain_id INT UNSIGNED DEFAULT NULL');

SELECT
    IF(MAX(LOCATE('access_time,ip,', cols) = 1), NULL, 'ADD INDEX idx_access_time_ip (access_time, ip)'),
    IF(MAX(LOCATE('ip,access_time,', cols) = 1), NULL, 'ADD INDEX idx_ip_access_time (ip, access_time)'),
    IF(MAX(LOCATE('domain_id,access_time,ip,', cols) = 1), NULL, 'ADD INDEX idx_domain_time_ip (domain_id, access_time, ip)'),
    IF(MAX(LOCATE('domain_id,ip,access_time,', cols) = 1), NULL, 'ADD INDEX idx_domain_ip_time (domain_id, ip, access_time)')
INTO @time_ip, @ip_time, @host_time, @host_ip
FROM (
    SELECT CONCAT(GROUP_CONCAT(column_name ORDER BY seq_in_index), ',') AS cols
    FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'access_log' AND index_type = 'BTREE'
    GROUP BY index_name
) indexes_in_db;

SET @changes = CONCAT_WS(', ', @add_host, @add_domain_id, @time_ip, @ip_time, @host_time, @host_ip);
SET @ddl = IF(@changes = '', 'SELECT ''Already up to date'' AS status',
              CONCAT('ALTER TABLE access_log ', @changes, ', ALGORITHM=INPLACE, LOCK=NONE'));
PREPARE access_host_ddl FROM @ddl;
EXECUTE access_host_ddl;
DEALLOCATE PREPARE access_host_ddl;

SHOW COLUMNS FROM access_log LIKE 'domain_id';
SHOW INDEX FROM access_log;

-- domain_id 为 0 表示未知，NULL 仅表示旧日志尚未分配域名。
CREATE TABLE IF NOT EXISTS access_domain (
  id INT UNSIGNED NOT NULL AUTO_INCREMENT,
  domain VARCHAR(253) NOT NULL COMMENT '域名；id=0 为缺省其他域名',
  first_seen DATETIME NOT NULL,
  last_seen DATETIME NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_domain (domain)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 缺省域名行（id=0）：非 *.yituliu.cn 的访问统一归入该行
SET @saved_sql_mode = @@sql_mode;
SET sql_mode = IF(@@sql_mode = '', 'NO_AUTO_VALUE_ON_ZERO', CONCAT(@@sql_mode, ',NO_AUTO_VALUE_ON_ZERO'));
INSERT INTO access_domain (id, domain, first_seen, last_seen) VALUES (0, '其他域名', NOW(), NOW())
ON DUPLICATE KEY UPDATE domain = '其他域名';
SET sql_mode = @saved_sql_mode;

CREATE TABLE IF NOT EXISTS access_stats_hourly (
  stat_day DATE NOT NULL,
  stat_hour TINYINT UNSIGNED NOT NULL,
  domain_id INT UNSIGNED NOT NULL,
  pv BIGINT NOT NULL,
  unique_ip BIGINT NOT NULL,
  PRIMARY KEY (stat_day, stat_hour, domain_id),
  KEY idx_domain_day (domain_id, stat_day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS access_stats_daily (
  stat_day DATE NOT NULL,
  domain_id INT UNSIGNED NOT NULL,
  pv BIGINT NOT NULL,
  unique_ip BIGINT NOT NULL,
  PRIMARY KEY (stat_day, domain_id),
  KEY idx_domain_day (domain_id, stat_day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS access_stats_dimension_daily (
  stat_day DATE NOT NULL,
  domain_id INT UNSIGNED NOT NULL,
  dimension_type VARCHAR(20) NOT NULL,
  dimension_value VARCHAR(100) NOT NULL,
  pv BIGINT NOT NULL,
  PRIMARY KEY (stat_day, domain_id, dimension_type, dimension_value),
  KEY idx_type_domain_day (dimension_type, domain_id, stat_day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE IF NOT EXISTS access_stats_page_daily (
  stat_day DATE NOT NULL,
  domain_id INT UNSIGNED NOT NULL,
  url VARCHAR(500) NOT NULL,
  pv BIGINT NOT NULL,
  unique_ip BIGINT NOT NULL,
  PRIMARY KEY (stat_day, domain_id, url),
  KEY idx_domain_day (domain_id, stat_day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

-- 按自然日记录汇总状态，报表仅复用已成功的完整日期。
CREATE TABLE IF NOT EXISTS access_stats_task (
  task_type VARCHAR(16) NOT NULL,
  stat_day DATE NOT NULL,
  status VARCHAR(16) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  started_at DATETIME DEFAULT NULL,
  finished_at DATETIME DEFAULT NULL,
  data_count BIGINT NOT NULL DEFAULT 0,
  error_message VARCHAR(255) DEFAULT NULL,
  PRIMARY KEY (task_type, stat_day)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
