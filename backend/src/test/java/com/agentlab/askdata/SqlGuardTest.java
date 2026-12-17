package com.agentlab.askdata;

import com.agentlab.askdata.sql.SqlGuard;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SqlGuardTest {

    @Test
    void allowsSelectAndWith() {
        assertEquals("SELECT 1", SqlGuard.check("SELECT 1;"));
        assertEquals("with t as (select 1 x) select * from t", SqlGuard.check("with t as (select 1 x) select * from t"));
        assertEquals("SELECT * FROM orders", SqlGuard.check("-- 注释\nSELECT * FROM orders /* hi */"));
    }

    @Test
    void keywordsInsideStringsAreFine() {
        SqlGuard.check("SELECT * FROM orders WHERE status = 'delete; drop'");
    }

    @Test
    void rejectsWritesAndMultipleStatements() {
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("DELETE FROM orders"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT 1; DROP TABLE orders"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("WITH x AS (DELETE FROM orders RETURNING *) SELECT * FROM x"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT * INTO OUTFILE '/tmp/x' FROM orders"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT FILE_READ('/etc/passwd')"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("  "));
    }

    @Test
    void rejectsDangerousFunctionsOfOtherDatabases() {
        // SQL Server
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT * FROM OPENROWSET('SQLNCLI', 'x', 'SELECT 1')"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT 1 WAITFOR DELAY '00:00:10'"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT * FROM OPENQUERY(lnk, 'SELECT 1')"));
        // PostgreSQL
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT pg_read_file('/etc/passwd')"));
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT pg_sleep(10)"));
        // Oracle
        assertThrows(IllegalArgumentException.class, () -> SqlGuard.check("SELECT UTL_HTTP.REQUEST('http://x') FROM dual"));
        // 正常的 T-SQL 写法不受影响
        assertEquals("SELECT TOP 10 city, SUM(pay_amount) AS gmv FROM sales_order GROUP BY city",
                SqlGuard.check("SELECT TOP 10 city, SUM(pay_amount) AS gmv FROM sales_order GROUP BY city"));
    }
}
