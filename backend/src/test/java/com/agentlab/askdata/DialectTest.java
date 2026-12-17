package com.agentlab.askdata;

import com.agentlab.askdata.sql.Dialect;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DialectTest {

    @Test
    void detectsFromJdbcProductName() {
        assertEquals(Dialect.SQLSERVER, Dialect.detect("Microsoft SQL Server"));
        assertEquals(Dialect.MYSQL, Dialect.detect("MySQL"));
        assertEquals(Dialect.MYSQL, Dialect.detect("MariaDB"));
        assertEquals(Dialect.POSTGRESQL, Dialect.detect("PostgreSQL"));
        assertEquals(Dialect.ORACLE, Dialect.detect("Oracle"));
        assertEquals(Dialect.H2, Dialect.detect("H2"));
        assertEquals(Dialect.OTHER, Dialect.detect("DM DBMS"));
    }

    @Test
    void sampleRowsSyntaxPerDialect() {
        assertEquals("SELECT TOP 3 * FROM [dbo].[sales_order]", Dialect.SQLSERVER.sampleRowsSql("dbo", "sales_order", 3));
        assertEquals("SELECT * FROM `orders` LIMIT 3", Dialect.MYSQL.sampleRowsSql(null, "orders", 3));
        assertEquals("SELECT * FROM \"public\".\"orders\" LIMIT 3", Dialect.POSTGRESQL.sampleRowsSql("public", "orders", 3));
        assertEquals("SELECT * FROM \"APP\".\"ORDERS\" FETCH FIRST 3 ROWS ONLY", Dialect.ORACLE.sampleRowsSql("APP", "ORDERS", 3));
    }
}
