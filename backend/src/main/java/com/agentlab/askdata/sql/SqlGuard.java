package com.agentlab.askdata.sql;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型生成的 SQL 绝不能直接信任。这是第一道防线（第二道是数据库账号只给 SELECT 权限）。
 * 规则：只允许单条 SELECT / WITH 查询，禁止写操作和危险函数。
 */
public final class SqlGuard {

    private static final Pattern LINE_COMMENT = Pattern.compile("--[^\\n]*");
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern STRING_LITERAL = Pattern.compile("'(?:[^']|'')*'");
    private static final Pattern FORBIDDEN = Pattern.compile(
            "\\b(INSERT|UPDATE|DELETE|MERGE|UPSERT|DROP|ALTER|CREATE|TRUNCATE|RENAME|GRANT|REVOKE|CALL|EXEC|EXECUTE"
                    + "|LOCK|UNLOCK|SHUTDOWN|BACKUP|RUNSCRIPT|SCRIPT|INTO|OUTFILE|DUMPFILE|LOAD_FILE"
                    + "|FILE_READ|FILE_WRITE|CSVREAD|CSVWRITE|LINK_SCHEMA|SLEEP|BENCHMARK"
                    // SQL Server：执行系统命令、读外部数据源、阻塞等待
                    + "|XP_\\w+|OPENROWSET|OPENQUERY|OPENDATASOURCE|OPENXML|BULK|WAITFOR"
                    // PostgreSQL：读服务器文件、睡眠、跨库连接
                    + "|PG_SLEEP\\w*|PG_READ_FILE|PG_READ_BINARY_FILE|PG_LS_DIR|LO_IMPORT|LO_EXPORT|DBLINK\\w*|COPY"
                    // Oracle：网络 / 文件 / 系统包
                    + "|UTL_\\w+|DBMS_\\w+)\\b",
            Pattern.CASE_INSENSITIVE);

    private SqlGuard() {}

    /** 校验并返回清理后的 SQL（去掉注释和结尾分号）；不合规抛 IllegalArgumentException */
    public static String check(String sql) {
        if (sql == null || sql.trim().isEmpty()) {
            throw new IllegalArgumentException("SQL 为空");
        }
        String cleaned = BLOCK_COMMENT.matcher(sql).replaceAll(" ");
        cleaned = LINE_COMMENT.matcher(cleaned).replaceAll(" ").trim();
        while (cleaned.endsWith(";")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }

        // 检查关键字前先去掉字符串常量，避免 WHERE remark = 'delete' 这种误杀
        String noStrings = STRING_LITERAL.matcher(cleaned).replaceAll("''");
        if (noStrings.contains(";")) {
            throw new IllegalArgumentException("一次只能执行一条 SQL");
        }
        String upper = noStrings.toUpperCase();
        if (!(upper.startsWith("SELECT") || upper.startsWith("WITH"))) {
            throw new IllegalArgumentException("只允许 SELECT 查询");
        }
        Matcher m = FORBIDDEN.matcher(noStrings);
        if (m.find()) {
            throw new IllegalArgumentException("SQL 中包含不允许的关键字：" + m.group(1).toUpperCase());
        }
        return cleaned;
    }
}
