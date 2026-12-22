package dev.tapri.dispatch.common;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

/** Thin helper over JdbcTemplate. SQL stays visible on purpose: the locking is the point. */
@Component
public class Db {
    private final JdbcTemplate jdbc;

    public Db(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> r = jdbc.queryForList(sql, args);
        return r.isEmpty() ? null : r.get(0);
    }

    public List<Map<String, Object>> all(String sql, Object... args) {
        return jdbc.queryForList(sql, args);
    }

    public int run(String sql, Object... args) {
        return jdbc.update(sql, args);
    }

    public static Object iso(Object ts) {
        return ts instanceof Timestamp t ? t.toInstant() : ts;
    }
}
