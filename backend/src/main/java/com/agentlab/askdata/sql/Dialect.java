package com.agentlab.askdata.sql;

/**
 * 数据库方言。不同数据库的 SQL 写法、元数据读取方式不一样，差异集中放在这里：
 *  - 取样例数据的语法（LIMIT / TOP / FETCH FIRST）
 *  - 标识符引号（`x` / [x] / "x"）
 *  - 告诉模型的写 SQL 注意事项（拼进系统提示词）
 * 新增一种数据库：加一个枚举值 + 在 detect() 里识别它 + 加上 JDBC 驱动依赖。
 */
public enum Dialect {

    MYSQL("MySQL",
            "取前 N 行用 LIMIT N；日期格式化用 DATE_FORMAT(d, '%Y-%m')，日期加减用 DATE_SUB(NOW(), INTERVAL 30 DAY)。"),
    POSTGRESQL("PostgreSQL",
            "取前 N 行用 LIMIT N；按月汇总用 date_trunc('month', d)，日期加减用 now() - interval '30 days'；"
                    + "整数相除会取整，算比例时先 ::numeric。"),
    SQLSERVER("SQL Server",
            "这是 T-SQL：取前 N 行用 SELECT TOP N（没有 LIMIT）；日期加减用 DATEADD(day, -30, GETDATE())，"
                    + "按月格式化用 FORMAT(d, 'yyyy-MM') 或 CONVERT(char(7), d, 120)；"
                    + "中文字符串常量要加 N 前缀，如 N'上海'；ORDER BY 不能单独出现在子查询/CTE 里（除非配合 TOP）；"
                    + "整数相除会取整，算比例时先乘 1.0。"),
    ORACLE("Oracle",
            "取前 N 行用 FETCH FIRST N ROWS ONLY（12c 及以上）；日期加减用 SYSDATE - 30，按月格式化用 TO_CHAR(d, 'YYYY-MM')；"
                    + "没有 LIMIT；列别名不要用双引号以外的写法。"),
    H2("H2",
            "取前 N 行用 LIMIT N；按月格式化用 FORMATDATETIME(d, 'yyyy-MM')，日期加减用 DATEADD('DAY', -30, CURRENT_DATE)；"
                    + "不要用 month、year、day、value 等关键字作列别名。"),
    OTHER("SQL", "使用标准 SQL。");

    private final String label;
    private final String hints;

    Dialect(String label, String hints) {
        this.label = label;
        this.hints = hints;
    }

    public static Dialect detect(String productName) {
        String p = productName == null ? "" : productName.toLowerCase();
        if (p.contains("mysql") || p.contains("mariadb")) return MYSQL;
        if (p.contains("postgres")) return POSTGRESQL;
        if (p.contains("sql server")) return SQLSERVER;
        if (p.contains("oracle")) return ORACLE;
        if (p.contains("h2")) return H2;
        return OTHER;
    }

    /** 表名来自元数据白名单，引号是为了处理大小写和特殊字符，不是为了防注入 */
    public String quote(String identifier) {
        switch (this) {
            case MYSQL: return "`" + identifier.replace("`", "``") + "`";
            case SQLSERVER: return "[" + identifier.replace("]", "]]") + "]";
            default: return "\"" + identifier.replace("\"", "\"\"") + "\"";
        }
    }

    public String sampleRowsSql(String schema, String table, int n) {
        String name = (schema == null || schema.isEmpty() || this == MYSQL || this == H2)
                ? quote(table) : quote(schema) + "." + quote(table);
        switch (this) {
            case SQLSERVER: return "SELECT TOP " + n + " * FROM " + name;
            case ORACLE: return "SELECT * FROM " + name + " FETCH FIRST " + n + " ROWS ONLY";
            default: return "SELECT * FROM " + name + " LIMIT " + n;
        }
    }

    public String getLabel() { return label; }
    public String getHints() { return hints; }
}
