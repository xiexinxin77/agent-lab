package com.agentlab.askdata.sql;

import com.agentlab.askdata.config.AskDataProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 通过 JDBC 元数据读取业务库的表结构（表名、字段、注释）。
 * 绝大多数数据库用标准的 DatabaseMetaData 就够了；SQL Server 的注释存在扩展属性 MS_Description 里，
 * 标准接口读不到，单独查系统视图。
 */
@Service
public class SchemaService {

    private final JdbcTemplate biz;
    private final String bizUrl;
    private final Set<String> includeTables = new HashSet<>();
    private volatile Dialect dialect;
    private volatile String version;

    public SchemaService(@Qualifier("bizJdbcTemplate") JdbcTemplate biz, AskDataProperties props) {
        this.biz = biz;
        this.bizUrl = props.getBizDb().getUrl();
        for (String t : props.getBizDb().getIncludeTables()) {
            if (t != null && !t.trim().isEmpty()) includeTables.add(t.trim().toLowerCase());
        }
    }

    public Dialect getDialect() {
        if (dialect == null) {
            biz.execute((ConnectionCallback<Void>) c -> {
                DatabaseMetaData md = c.getMetaData();
                dialect = Dialect.detect(md.getDatabaseProductName());
                version = md.getDatabaseProductVersion();
                return null;
            });
        }
        return dialect;
    }

    /** 给人和模型看的方言描述，比如 "MySQL 8.0.36" / "SQL Server 16.00.4135" */
    public String dialect() {
        Dialect d = getDialect();
        String name = d.getLabel();
        if (d == Dialect.H2 && bizUrl != null && bizUrl.toUpperCase().contains("MODE=MYSQL")) {
            name = name + "（MySQL 兼容模式）";
        }
        return name + " " + version;
    }

    public List<Map<String, Object>> listTables() {
        Dialect d = getDialect();
        return biz.execute((ConnectionCallback<List<Map<String, Object>>>) c -> {
            Map<String, String> extra = d == Dialect.SQLSERVER ? sqlServerTableComments(c) : new HashMap<>();
            List<Map<String, Object>> out = new ArrayList<>();
            try (ResultSet rs = c.getMetaData().getTables(c.getCatalog(), c.getSchema(), "%", new String[]{"TABLE", "VIEW"})) {
                while (rs.next()) {
                    String name = rs.getString("TABLE_NAME");
                    if (!includeTables.isEmpty() && !includeTables.contains(name.toLowerCase())) {
                        continue;
                    }
                    Map<String, Object> t = new LinkedHashMap<>();
                    t.put("table", name);
                    t.put("comment", firstNonEmpty(rs.getString("REMARKS"), extra.get(name)));
                    out.add(t);
                }
            }
            return out;
        });
    }

    public boolean tableExists(String table) {
        return realName(table) != null;
    }

    /** 表结构 + 3 行样例数据。样例数据能让模型知道字段里的值长什么样（比如状态是 'PAID' 还是 '已支付'）。 */
    public Map<String, Object> describeTable(String table) {
        String name = realName(table);
        if (name == null) {
            throw new IllegalArgumentException("表不存在：" + table);
        }
        Dialect d = getDialect();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("table", name);
        String[] schemaHolder = new String[1];
        out.put("columns", biz.execute((ConnectionCallback<List<Map<String, Object>>>) c -> {
            schemaHolder[0] = c.getSchema();
            Map<String, String> extra = d == Dialect.SQLSERVER ? sqlServerColumnComments(c, name) : new HashMap<>();
            List<Map<String, Object>> cols = new ArrayList<>();
            try (ResultSet rs = c.getMetaData().getColumns(c.getCatalog(), c.getSchema(), name, "%")) {
                while (rs.next()) {
                    String col = rs.getString("COLUMN_NAME");
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", col);
                    m.put("type", rs.getString("TYPE_NAME"));
                    m.put("comment", firstNonEmpty(rs.getString("REMARKS"), extra.get(col)));
                    cols.add(m);
                }
            }
            return cols;
        }));
        try {
            // 表名已经过白名单校验（realName），这里拼接是安全的
            out.put("sample_rows", biz.queryForList(d.sampleRowsSql(schemaHolder[0], name, 3)));
        } catch (DataAccessException e) {
            out.put("sample_rows", "获取样例失败：" + e.getMessage());
        }
        return out;
    }

    /** 大小写不敏感地找到真实表名，找不到返回 null */
    private String realName(String table) {
        for (Map<String, Object> t : listTables()) {
            String n = String.valueOf(t.get("table"));
            if (n.equalsIgnoreCase(table)) return n;
        }
        return null;
    }

    // —— SQL Server：注释在扩展属性 MS_Description 里 ——

    private static Map<String, String> sqlServerTableComments(Connection c) throws SQLException {
        String sql = "SELECT o.name, CAST(ep.value AS NVARCHAR(4000)) FROM sys.objects o "
                + "JOIN sys.schemas s ON s.schema_id = o.schema_id "
                + "JOIN sys.extended_properties ep ON ep.major_id = o.object_id AND ep.minor_id = 0 "
                + "AND ep.class = 1 AND ep.name = 'MS_Description' "
                + "WHERE o.type IN ('U', 'V') AND s.name = ?";
        return queryPairs(c, sql, c.getSchema());
    }

    private static Map<String, String> sqlServerColumnComments(Connection c, String table) throws SQLException {
        String sql = "SELECT col.name, CAST(ep.value AS NVARCHAR(4000)) FROM sys.columns col "
                + "JOIN sys.objects o ON o.object_id = col.object_id "
                + "JOIN sys.schemas s ON s.schema_id = o.schema_id "
                + "JOIN sys.extended_properties ep ON ep.major_id = col.object_id AND ep.minor_id = col.column_id "
                + "AND ep.class = 1 AND ep.name = 'MS_Description' "
                + "WHERE s.name = ? AND o.name = ?";
        return queryPairs(c, sql, c.getSchema(), table);
    }

    private static Map<String, String> queryPairs(Connection c, String sql, String... params) throws SQLException {
        Map<String, String> m = new HashMap<>();
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setString(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) m.put(rs.getString(1), rs.getString(2));
            }
        }
        return m;
    }

    private static String firstNonEmpty(String a, String b) {
        if (a != null && !a.isEmpty()) return a;
        return b == null ? "" : b;
    }
}
