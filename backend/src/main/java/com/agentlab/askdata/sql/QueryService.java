package com.agentlab.askdata.sql;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 在业务库上执行（已通过 SqlGuard 的）只读查询，run_sql 和 render_chart 共用。 */
@Service
public class QueryService {

    private final JdbcTemplate biz;

    public QueryService(@Qualifier("bizJdbcTemplate") JdbcTemplate biz) {
        this.biz = biz;
    }

    /**
     * @return {columns: [...], rows: [[...]], row_count: n, truncated: bool}
     * @throws IllegalArgumentException SQL 未通过安全检查
     * @throws org.springframework.dao.DataAccessException SQL 执行失败
     */
    public Map<String, Object> query(String rawSql, int maxRows) {
        String sql = SqlGuard.check(rawSql);
        return biz.query(sql, rs -> {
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
    }

    /** 取异常最底层的原因，数据库的原始报错对模型最有用 */
    public static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null) root = root.getCause();
        return root.getMessage();
    }

    private static Object toJsonFriendly(Object v) {
        if (v instanceof BigDecimal) {
            // 输出为 JSON 数字（前端可直接画图）；application.yml 里开了 write-bigdecimal-as-plain，
            // 不会出现 3.2E+7 这种科学计数法——模型读科学计数法容易出错
            return ((BigDecimal) v).stripTrailingZeros();
        }
        if (v == null || v instanceof Number || v instanceof Boolean || v instanceof String) {
            return v;
        }
        return v.toString();  // 日期、时间等统一转字符串
    }
}
