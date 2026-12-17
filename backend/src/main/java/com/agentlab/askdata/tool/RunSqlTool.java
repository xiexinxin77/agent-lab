package com.agentlab.askdata.tool;

import com.agentlab.askdata.config.AskDataProperties;
import com.agentlab.askdata.sql.SqlGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@Order(3)  // 工具顺序固定，请求前缀不变，便于命中模型厂商的前缀缓存
public class RunSqlTool implements AgentTool {

    private final JdbcTemplate biz;
    private final ObjectMapper mapper;
    private final int maxRows;

    public RunSqlTool(@Qualifier("bizJdbcTemplate") JdbcTemplate biz, ObjectMapper mapper, AskDataProperties props) {
        this.biz = biz;
        this.mapper = mapper;
        this.maxRows = props.getAgent().getMaxResultRows();
    }

    @Override
    public String name() { return "run_sql"; }

    @Override
    public String description() {
        return "在业务数据库上执行一条只读 SELECT 查询并返回结果（最多 " + maxRows + " 行）。"
                + "只允许 SELECT/WITH；出错时会返回错误信息，请根据错误修正 SQL 后重试。";
    }

    @Override
    public ObjectNode parameters() {
        return Schema.object()
                .string("sql", "要执行的 SELECT 语句", true)
                .string("purpose", "这条 SQL 想回答什么，一句话说明（展示给用户看）", false)
                .build();
    }

    @Override
    public ToolResult execute(JsonNode args) {
        String sql;
        try {
            sql = SqlGuard.check(args.path("sql").asText(null));
        } catch (IllegalArgumentException e) {
            return ToolResult.error("SQL 未通过安全检查：" + e.getMessage());
        }
        try {
            Map<String, Object> result = biz.query(sql, rs -> {
                ResultSetMetaData md = rs.getMetaData();
                List<String> columns = new ArrayList<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    columns.add(md.getColumnLabel(i));
                }
                List<List<Object>> rows = new ArrayList<>();
                boolean truncated = false;
                while (rs.next()) {
                    if (rows.size() >= maxRows) {
                        truncated = true;
                        break;
                    }
                    List<Object> row = new ArrayList<>();
                    for (int i = 1; i <= columns.size(); i++) {
                        row.add(toJsonFriendly(rs.getObject(i)));
                    }
                    rows.add(row);
                }
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("columns", columns);
                r.put("rows", rows);
                r.put("row_count", rows.size());
                r.put("truncated", truncated);
                return r;
            });
            return ToolResult.ok(mapper.writeValueAsString(result), result);
        } catch (Exception e) {
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            return ToolResult.error("SQL 执行失败：" + root.getMessage());
        }
    }

    private static Object toJsonFriendly(Object v) {
        if (v == null || v instanceof Number || v instanceof Boolean || v instanceof String) {
            return v instanceof BigDecimal ? ((BigDecimal) v).stripTrailingZeros().toPlainString() : v;
        }
        return v.toString();  // 日期、时间等统一转字符串
    }
}
