-- MySQL 8。先执行 access_domain_upgrade.sql，再在同一库的新连接中执行本文件。
-- 来源必须是已停止写入、未在其他流程导入过的 ef.yituliu.cn 独立日志。
-- 不改源表，不覆盖主表。断线后重新执行整个文件。请勿删改进度表或并行运行。
-- 另一连接查看进度：SELECT * FROM access_log_copy1_merge_state;
SELECT DATABASE() AS target_database, VERSION() AS mysql_version;

CREATE TABLE IF NOT EXISTS access_log_copy1_merge_state (
    job_id TINYINT NOT NULL PRIMARY KEY,
    domain_id INT UNSIGNED NOT NULL,
    upper_id BIGINT NOT NULL,
    last_id BIGINT NOT NULL DEFAULT -1,
    source_rows BIGINT NOT NULL,
    copied_rows BIGINT NOT NULL DEFAULT 0,
    requeued_days INT NOT NULL DEFAULT 0,
    status VARCHAR(12) NOT NULL DEFAULT 'RUNNING',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB;

DROP PROCEDURE IF EXISTS merge_access_log_copy1_ef_v1;
DELIMITER $$
CREATE PROCEDURE merge_access_log_copy1_ef_v1(IN p_batch INT, IN p_pause_ms INT)
SQL SECURITY INVOKER
BEGIN
    DECLARE v_locked INT DEFAULT 0;
    DECLARE v_domain BIGINT;
    DECLARE v_low, v_high, v_last, v_next, v_total, v_done, v_count, v_batch_rows BIGINT;
    DECLARE v_first_time, v_last_time DATETIME;
    DECLARE v_device_width, v_required_width, v_wrong_host, v_long_path, v_days INT;
    DECLARE v_status VARCHAR(12);
    DECLARE EXIT HANDLER FOR SQLEXCEPTION
    BEGIN
        ROLLBACK;
        IF v_locked = 1 THEN
            DROP TEMPORARY TABLE IF EXISTS tmp_ef_copy1_days;
            DO RELEASE_LOCK('merge_access_log_copy1_ef_v1');
        END IF;
        RESIGNAL;
    END;

    IF @@autocommit <> 1 OR p_batch NOT BETWEEN 1 AND 20000 OR p_pause_ms NOT BETWEEN 0 AND 5000 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Use autocommit=1, batch 1..20000, pause 0..5000 ms';
    END IF;
    IF NOT (FIND_IN_SET('STRICT_TRANS_TABLES', @@sql_mode) OR FIND_IN_SET('STRICT_ALL_TABLES', @@sql_mode)) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Strict SQL mode required to prevent truncation';
    END IF;
    SELECT GET_LOCK('merge_access_log_copy1_ef_v1', 0) INTO v_locked;
    IF COALESCE(v_locked, 0) <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Another copy1 import is running';
    END IF;

    -- 主表 ID 必须是有符号 BIGINT。分批断点要求目标表及任务表支持事务。
    IF (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name IN ('access_log','access_domain','access_stats_task','access_log_copy1_merge_state')
        AND engine='InnoDB') <> 4
       OR (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
           AND table_name='access_log' AND column_name IN ('site_host','domain_id')) <> 2
       OR NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE()
           AND table_name='access_log' AND column_name='id' AND data_type='bigint'
           AND column_type NOT LIKE '%unsigned%') THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Check target schema, signed BIGINT id and access_domain_upgrade.sql';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM access_log_copy1_merge_state WHERE job_id=1) THEN
        -- 一次扫描检查源表，先排除串站、字段溢出和不适用的 ID，再写主表。
        SELECT MIN(id), MAX(id), COUNT(*), MIN(access_time), MAX(access_time), MAX(CHAR_LENGTH(device)),
               MAX(LOWER(TRIM(url)) REGEXP '^(https?:)?//'
                   AND LOWER(TRIM(url)) NOT REGEXP '^(https?:)?//ef[.]yituliu[.]cn[.]?(:[0-9]+)?([/?#]|$)'),
               MAX(LEFT(TRIM(url),1)='/' AND CHAR_LENGTH(SUBSTRING_INDEX(TRIM(url),'?',1))
                   + IF(LEFT(TRIM(url),2)='//',6,CHAR_LENGTH('https://ef.yituliu.cn')) > 500)
        INTO v_low, v_high, v_total, v_first_time, v_last_time, v_required_width, v_wrong_host, v_long_path
        FROM access_log_copy1;
        IF v_total=0 OR v_low < 0 OR EXISTS (SELECT 1 FROM access_log WHERE id < 0) THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Expected non-empty source and non-negative IDs in both tables before first run';
        END IF;
        IF v_wrong_host OR v_long_path THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Source contains another host or a path too long to prefix with ef.yituliu.cn';
        END IF;
        SELECT MAX(character_maximum_length) INTO v_device_width FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='access_log' AND column_name='device';
        IF v_device_width IS NULL OR v_required_width > v_device_width THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Widen access_log.device to VARCHAR(50) first. See deployment guide';
        END IF;

        START TRANSACTION;
        INSERT INTO access_domain(domain, first_seen, last_seen)
        VALUES ('ef.yituliu.cn', v_first_time, v_last_time)
        ON DUPLICATE KEY UPDATE first_seen=LEAST(first_seen, v_first_time), last_seen=GREATEST(last_seen, v_last_time);
        SELECT id INTO v_domain FROM access_domain WHERE domain='ef.yituliu.cn';
        IF EXISTS (SELECT 1 FROM access_log WHERE domain_id=v_domain
                   AND access_time BETWEEN v_first_time AND v_last_time) THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Existing ef.yituliu.cn logs overlap source dates. Check for duplicate imports';
        END IF;
        INSERT INTO access_log_copy1_merge_state(job_id,domain_id,upper_id,source_rows)
        VALUES (1,v_domain,v_high,v_total);
        COMMIT;
    END IF;

    SELECT domain_id, upper_id, last_id, source_rows, copied_rows, status
    INTO v_domain, v_high, v_last, v_total, v_done, v_status
    FROM access_log_copy1_merge_state WHERE job_id=1;
    IF NOT EXISTS (SELECT 1 FROM access_domain WHERE id=v_domain AND domain='ef.yituliu.cn')
       OR NOT ((SELECT MAX(id) FROM access_log_copy1) <=> v_high) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Domain or source changed. Stop and inspect the snapshot';
    END IF;

    -- 主键范围翻页。源 ID x 映射为 -1-x，和线上正数雪花 ID 分开，遇冲突直接报错。
    WHILE v_last < v_high DO
        SET TRANSACTION ISOLATION LEVEL READ COMMITTED;
        START TRANSACTION;
        SELECT MAX(batch_ids.id), COUNT(*) INTO v_next, v_batch_rows
        FROM (SELECT id FROM access_log_copy1
              WHERE id > v_last AND id <= v_high ORDER BY id LIMIT p_batch) AS batch_ids;
        IF v_next IS NULL THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Missing source IDs in frozen range';
        END IF;

        -- 与上报接口一样去掉查询串。站内路径补齐主机，保留来源表原始数据。
        INSERT INTO access_log
            (id, domain_id, site_host, url, ip, region, referer, device, browser, os, user_agent, access_time)
        SELECT -1 - s.id, v_domain, 'ef.yituliu.cn',
               TRIM(TRAILING '/' FROM CASE WHEN LEFT(s.clean_url,2)='//' THEN CONCAT('https:',s.clean_url)
                    WHEN LEFT(s.clean_url,1)='/' THEN CONCAT('https://ef.yituliu.cn',s.clean_url)
                    ELSE COALESCE(NULLIF(s.clean_url,''),'Empty') END),
               s.ip, s.region, SUBSTRING_INDEX(s.referer,'?',1), s.device, s.browser, s.os, s.user_agent, s.access_time
        FROM (SELECT c.*, SUBSTRING_INDEX(TRIM(c.url),'?',1) AS clean_url
              FROM access_log_copy1 AS c WHERE c.id > v_last AND c.id <= v_next) AS s
        ORDER BY s.id;
        SET v_count = ROW_COUNT();
        IF v_count <> v_batch_rows THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Batch count mismatch';
        END IF;
        SET v_done = v_done + v_count;
        UPDATE access_log_copy1_merge_state SET last_id=v_next, copied_rows=v_done WHERE job_id=1;
        COMMIT;
        SET v_last = v_next;
        IF p_pause_ms > 0 AND v_last < v_high THEN
            DO SLEEP(p_pause_ms / 1000.0);
        END IF;
    END WHILE;

    -- 负数 ID 区间在首次导入前为空，按区间复核，避免依赖在线主表的总行数。
    SELECT COUNT(*) INTO v_count FROM access_log
    WHERE id BETWEEN (-1 - v_high) AND -1 AND domain_id=v_domain AND site_host='ef.yituliu.cn';
    IF v_done <> v_total OR v_count <> v_total OR (SELECT COUNT(*) FROM access_log_copy1) <> v_total THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Source/checkpoint/target counts differ. Inspect before retry';
    END IF;

    IF v_status <> 'DONE' THEN
        DROP TEMPORARY TABLE IF EXISTS tmp_ef_copy1_days;
        CREATE TEMPORARY TABLE tmp_ef_copy1_days (stat_day DATE PRIMARY KEY) ENGINE=InnoDB;
        SET TRANSACTION ISOLATION LEVEL READ COMMITTED;
        START TRANSACTION;
        INSERT INTO tmp_ef_copy1_days SELECT DISTINCT DATE(access_time) FROM access_log_copy1;
        COMMIT;

        -- 标记受影响的已有汇总，合并结束后手动重算。
        SET TRANSACTION ISOLATION LEVEL REPEATABLE READ;
        START TRANSACTION;
        UPDATE access_stats_task AS t
        JOIN tmp_ef_copy1_days AS d ON d.stat_day=t.stat_day
        SET t.status='PENDING', t.finished_at=NULL, t.error_message=NULL
        WHERE t.task_type='DAY' AND t.status IN ('SUCCESS','FAILED');
        SET v_days = ROW_COUNT();
        UPDATE access_log_copy1_merge_state SET status='DONE', requeued_days=v_days WHERE job_id=1;
        COMMIT;
        DROP TEMPORARY TABLE tmp_ef_copy1_days;
    END IF;
    DO RELEASE_LOCK('merge_access_log_copy1_ef_v1');
    SELECT s.status, d.domain, s.source_rows, s.copied_rows, v_count AS verified_rows, s.requeued_days
    FROM access_log_copy1_merge_state AS s JOIN access_domain AS d ON d.id=s.domain_id WHERE s.job_id=1;
END$$
DELIMITER ;

-- 每批 5000 行，批间休息 100 毫秒。低峰执行，复制压力高可调为 (1000, 300)。
CALL merge_access_log_copy1_ef_v1(5000, 100);
DROP PROCEDURE IF EXISTS merge_access_log_copy1_ef_v1;
