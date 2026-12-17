package com.agentlab.askdata.sql;

import com.agentlab.askdata.config.AskDataProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 通过 JDBC 元数据读取业务库的表结构（表名、字段、注释），换成 MySQL 等库也能用。 */
@Service
public class SchemaService {

    private final JdbcTemplate biz;
    private final String bizUrl;
    private final java.util.Set<String> includeTables = new java.util.HashSet<>();

    public SchemaService(@Qualifier("bizJdbcTemplate") JdbcTemplate biz, AskDataProperties props) {
        this.biz = biz;
        this.bizUrl = props.getBizDb().getUrl();
        for (String t : props.getBizDb().getIncludeTables()) {
            if (t != null && !t.trim().isEmpty()) includeTables.add(t.trim().toLowerCase());
        }
    }

    /** 数据库方言，比如 "H2 2.1.214" / "MySQL 8.0.36"，告诉模型该写哪种 SQL */
    public String dialect() {
        return biz.execute((ConnectionCallback<String>) c -> {
            DatabaseMetaData md = c.getMetaData();
            String name = md.getDatabaseProductName();
            if (bizUrl != null && bizUrl.startsWith("jdbc:h2:") && bizUrl.toUpperCase().contains("MODE=MYSQL")) {
                name = name + "（MySQL 兼容模式）";
            }
            return name + " " + md.getDatabaseProductVersion();
        });
    }

    public List<Map<String, Object>> listTables() {
        return biz.execute((ConnectionCallback<List<Map<String, Object>>>) c -> {
            List<Map<String, Object>> out = new ArrayList<>();
            DatabaseMetaData md = c.getMetaData();
            try (ResultSet rs = md.getTables(c.getCatalog(), c.getSchema(), "%", new String[]{"TABLE", "VIEW"})) {
                while (rs.next()) {
                    String name = rs.getString("TABLE_NAME");
                    if (!includeTables.isEmpty() && !includeTables.contains(name.toLowerCase())) {
                        continue;
                    }
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("table", name);
                    t.put("comment", nullToEmpty(rs.getString("REMARKS")));
                    out.add(t);
                }
            }
            return out;
        });
    }

    public boolean tableExists(String table) {
        for (Map<String, Object> t : listTables()) {
            if (String.valueOf(t.get("table")).equalsIgnoreCase(table)) {
                return true;
            }
        }
        return false;
    }

    /** 表结构 + 3 行样例数据。样例数据能让模型知道字段里的值长什么样（比如状态是 'PAID' 还是 '已支付'）。 */
    public Map<String, Object> describeTable(String table) {
        if (!tableExists(table)) {
            throw new IllegalArgumentException("表不存在：" + table);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", table);
        out.put("columns", biz.execute((ConnectionCallback<List<Map<String, Object>>>) c -> {
            List<Map<String, Object>> cols = new ArrayList<>();
            try (ResultSet rs = c.getMetaData().getColumns(c.getCatalog(), c.getSchema(), table, "%")) {
                while (rs.next()) {
                    Map<String, Object> col = new LinkedHashMap<>();
                    col.put("name", rs.getString("COLUMN_NAME"));
                    col.put("type", rs.getString("TYPE_NAME"));
                    col.put("comment", nullToEmpty(rs.getString("REMARKS")));
                    cols.add(col);
                }
            }
            return cols;
        }));
        try {
            // 表名已经过白名单校验（tableExists），这里拼接是安全的
            out.put("sample_rows", biz.queryForList("SELECT * FROM " + table + " LIMIT 3"));
        } catch (DataAccessException e) {
            out.put("sample_rows", "获取样例失败：" + e.getMessage());
        }
        return out;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
