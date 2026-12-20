package com.lhs.service.admin;

import com.lhs.common.enums.ResultCode;
import com.lhs.common.exception.ServiceException;
import com.lhs.entity.dto.AccessScope;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.IDN;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static com.lhs.entity.dto.AccessScope.*;

@Component
public class AccessSites {
    public record Option(long value, String label) {}
    static final List<String> ARK_HOSTS = List.of("ark.yituliu.cn", "yituliu.site");
    private final JdbcTemplate jdbc;
    private final Cache<String, Long> ids = CacheBuilder.newBuilder()
            .maximumSize(4096).expireAfterWrite(Duration.ofMinutes(1)).build();

    public AccessSites(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Option> options() {
        List<Option> options = new ArrayList<>(jdbc.query(
                "SELECT id, domain FROM access_domain WHERE id <> 0 ORDER BY domain",
                (rs, n) -> new Option(rs.getLong(1), rs.getString(2))));
        options.add(new Option(0, "其他域名"));
        return options;
    }

    /** 只把任意前缀的 .yituliu.cn 子域名当作可登记域名；其他主机统一归入缺省 0（其他域名）。 */
    static boolean isYituliuCnHost(String host) {
        if (host == null) return false;
        String value = host.trim().toLowerCase(Locale.ROOT);
        if (value.endsWith(".")) value = value.substring(0, value.length() - 1);
        return value.endsWith(".yituliu.cn") && value.length() > ".yituliu.cn".length();
    }

    // 兼容旧客户端的单站参数。空 ID 列表表示全部，未找到的旧站点不能退化为查全部。
    public AccessScope resolve(String site, List<Long> domainIds) {
        if (site == null || "all".equals(site)) return domainIds == null ? ALL : new AccessScope(domainIds);
        if (domainIds != null && !domainIds.isEmpty()) throw invalid();
        if ("unknown".equals(site) || "其他域名".equals(site)) return UNKNOWN;
        if (site.matches("[0-9]{1,10}")) return new AccessScope(List.of(Long.parseLong(site)));
        String host = normalize(site.trim());
        List<Long> matches = options().stream()
                .filter(o -> "ark".equals(site) ? ARK_HOSTS.contains(o.label) : o.label.equals(host))
                .map(Option::value).toList();
        if (matches.isEmpty()) throw invalid();
        return new AccessScope(matches);
    }

    private ServiceException invalid() {
        return new ServiceException(ResultCode.PARAM_IS_INVALID, "域名筛选参数无效");
    }

    long domainId(String host, LocalDateTime time) {
        if (!isYituliuCnHost(host)) return 0L;
        Long cached = ids.getIfPresent(host);
        if (cached != null) return cached;
        long id = register(host, time, time);
        ids.put(host, id);
        return id;
    }

    // 回填事务使用 register，防止把尚未提交的 ID 写入缓存。
    long register(String host, LocalDateTime first, LocalDateTime last) {
        if (!isYituliuCnHost(host)) return 0L;
        jdbc.update("""
                INSERT INTO access_domain (domain, first_seen, last_seen) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE first_seen = LEAST(first_seen, ?), last_seen = GREATEST(last_seen, ?)
                """, host, first, last, first, last);
        return jdbc.queryForObject("SELECT id FROM access_domain WHERE domain = ?", Long.class, host);
    }

    static String historicalHost(String url, String storedHost, LocalDate day) {
        String value = url == null ? "" : url.trim();
        String host = httpHost(value, false);
        if (host != null) return host;
        String stored = storedHost == null ? null : normalize(storedHost);
        if (stored != null) return stored;
        if (value.isEmpty() || "Empty".equalsIgnoreCase(value) || "Unknown".equalsIgnoreCase(value)
                || (value.startsWith("/") && !value.startsWith("//") && !value.contains("\\"))) {
            return day.isBefore(LocalDate.of(2025, 1, 1)) ? "yituliu.site" : "ark.yituliu.cn";
        }
        return null;
    }

    /** 有完整 URL 时校对 Origin。只有站内路径时才允许单独使用 Origin 补足。 */
    public String identify(String url, String origin) {
        if (url == null || url.isBlank()) return null;
        String value = url.trim();
        String source = origin == null ? null : httpHost(origin.trim(), true);
        if (origin != null && source == null) return null;
        String host = value.startsWith("/") && !value.startsWith("//") && !value.contains("\\")
                ? source : httpHost(value, false);
        if (host == null || (source != null && !source.equals(host))) return null;
        return host;
    }

    static String httpHost(String url, boolean origin) {
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) return null;
            if (origin && (!"".equals(uri.getRawPath()) || uri.getRawQuery() != null || uri.getRawFragment() != null)) {
                return null;
            }
            String authority = uri.getRawAuthority();
            if (authority == null || authority.contains("@")) return null;
            int port = authority.lastIndexOf(':');
            if (port >= 0) {
                String number = authority.substring(port + 1);
                if (!number.matches("[0-9]{1,5}") || Integer.parseInt(number) > 65535) return null;
                authority = authority.substring(0, port);
            }
            return normalize(authority);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String normalize(String value) {
        try {
            String host = IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
            return host.length() <= 253 && host.contains(".") && !host.endsWith(".") ? host : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
