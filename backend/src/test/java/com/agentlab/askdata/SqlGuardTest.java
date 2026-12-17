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
}
