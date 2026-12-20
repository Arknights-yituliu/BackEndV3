package com.lhs.service.admin;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

/** 本地访问日志测试脚本共用的小工具。 */
final class AccessTestSupport {
    private static final Logger log = LoggerFactory.getLogger(AccessTestSupport.class);

    private AccessTestSupport() {
    }

    /**
     * 确保 access_domain 有一行 id=0 的缺省域名记录（domain='其他域名'）。
     * 该列默认是 ascii，需要先改成 utf8mb4 才能存中文；插入 id=0 需要临时 NO_AUTO_VALUE_ON_ZERO，
     * 避免 MySQL 把 0 当作自增值重新分配。
     */
    static void ensureDefaultDomain(JdbcTemplate jdbc) {
        log.info("检查 access_domain 缺省域名行（id=0，其他域名）...");
        String charset = jdbc.queryForObject("""
                SELECT character_set_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'access_domain' AND column_name = 'domain'
                """, String.class);
        if (charset != null && !"utf8mb4".equalsIgnoreCase(charset)) {
            log.info("access_domain.domain 当前字符集为 {}，开始 ALTER 为 utf8mb4（若长时间停在这里，请检查是否有其他连接占用 access_domain 导致等元数据锁）...", charset);
            long start = System.nanoTime();
            jdbc.execute("""
                    ALTER TABLE access_domain
                    MODIFY COLUMN domain VARCHAR(253) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL
                    """);
            log.info("access_domain.domain 字符集修改完成，耗时 {} ms",
                    (System.nanoTime() - start) / 1_000_000);
        } else {
            log.info("access_domain.domain 已是 utf8mb4 字符集");
        }
        log.info("写入/更新 access_domain id=0 缺省行（domain=其他域名）...");
        jdbc.execute((ConnectionCallback<Void>) conn -> {
            String originalMode;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT @@SESSION.sql_mode")) {
                rs.next();
                originalMode = rs.getString(1);
            }
            try {
                try (Statement st = conn.createStatement()) {
                    st.execute("SET SESSION sql_mode = IF(@@sql_mode = '', 'NO_AUTO_VALUE_ON_ZERO',"
                            + " IF(FIND_IN_SET('NO_AUTO_VALUE_ON_ZERO', @@sql_mode) > 0, @@sql_mode,"
                            + " CONCAT(@@sql_mode, ',NO_AUTO_VALUE_ON_ZERO')))");
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO access_domain (id, domain, first_seen, last_seen) "
                                + "VALUES (0, '其他域名', NOW(), NOW()) "
                                + "ON DUPLICATE KEY UPDATE domain = '其他域名'")) {
                    ps.executeUpdate();
                }
            } finally {
                if (originalMode != null) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("SET SESSION sql_mode = '" + originalMode.replace("'", "''") + "'");
                    }
                }
            }
            return null;
        });
        log.info("access_domain 缺省行就绪");
    }
}
