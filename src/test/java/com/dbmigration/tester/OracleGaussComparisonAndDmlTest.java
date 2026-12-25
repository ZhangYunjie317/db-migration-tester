package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.*;
import static org.junit.jupiter.api.Assertions.*;

import com.dbmigration.tester.engine.DmlVerifier;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.model.BoundSqlResult;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.sql.Types;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class OracleGaussComparisonAndDmlTest {

    @Test
    void normalizesOracleGaussTemporalAndClobTypesAndHandlesNaN() {
        ResultComparator cmp = new ResultComparator();
        assertEquals(ResultComparator.typeCategory(Types.DATE), ResultComparator.typeCategory(Types.TIMESTAMP));
        assertEquals(ResultComparator.typeCategory(Types.CLOB), ResultComparator.typeCategory(Types.VARCHAR));
        assertEquals(ResultComparator.typeCategory(Types.NCLOB), ResultComparator.typeCategory(Types.NVARCHAR));

        assertDoesNotThrow(() -> ResultComparator.norm(new JsonPrimitive("NaN")));
        assertDoesNotThrow(() -> ResultComparator.norm(new JsonPrimitive("Infinity")));

        JsonArray oraCols = new JsonArray();
        oraCols.add(jo("name", "CREATED_AT", "type", "DATE", "jdbcType", Types.TIMESTAMP));
        oraCols.add(jo("name", "NOTE", "type", "CLOB", "jdbcType", Types.CLOB));
        JsonArray gauCols = new JsonArray();
        gauCols.add(jo("name", "created_at", "type", "DATE", "jdbcType", Types.DATE));
        gauCols.add(jo("name", "note", "type", "TEXT", "jdbcType", Types.VARCHAR));

        JsonArray oraRows = new JsonArray();
        JsonArray r1 = new JsonArray();
        r1.add("2025-02-01");
        r1.add(JsonNull.INSTANCE);
        oraRows.add(r1);

        JsonArray gauRows = new JsonArray();
        JsonArray r2 = new JsonArray();
        r2.add("2025-02-01");
        r2.add("");
        gauRows.add(r2);

        JsonObject a = jo("columns", oraCols, "rows", oraRows, "count", 1, "truncated", false);
        JsonObject z = jo("columns", gauCols, "rows", gauRows, "count", 1, "truncated", false);

        JsonObject strict = cmp.compare(a, z, false, false);
        assertTrue(b(strict, "structureEqual"));
        assertTrue(strict.getAsJsonArray("columnMetaDiffs").toString().contains("同类可比较"));
        assertFalse(b(strict, "rowsEqual"));
        assertTrue(b(strict, "emptyNullOnly"));

        JsonObject oracleCompat = cmp.compare(a, z, false, true);
        assertTrue(b(oracleCompat, "structureEqual"));
        assertTrue(b(oracleCompat, "rowsEqual"));
        assertEquals("测试通过", s(oracleCompat, "status"));
    }

    @Test
    void verifiesUpdateWithQuotesAndFunctionsAndInsertWithLiterals() {
        DmlVerifier verifier = new DmlVerifier();

        BoundSqlResult upd = new BoundSqlResult();
        upd.sql = "UPDATE users SET name = NVL(?, 'a'), status = 'DONE' WHERE id = ? AND code = 'D001'";
        upd.values.addAll(Arrays.asList("Alice2", 10));
        BoundSqlResult updCheck = verifier.verifyBound(upd);
        assertNotNull(updCheck);
        assertTrue(updCheck.sql.startsWith("SELECT * FROM users WHERE "));
        assertEquals(1, updCheck.values.size());
        assertEquals(10, updCheck.values.get(0));

        BoundSqlResult ins = new BoundSqlResult();
        ins.sql = "INSERT INTO users (id, name, status, created_at) VALUES (?, ?, 'ACTIVE', SYSDATE)";
        ins.values.addAll(Arrays.asList(99, "Bob"));
        BoundSqlResult insCheck = verifier.verifyBound(ins);
        assertNotNull(insCheck);
        assertTrue(insCheck.sql.contains("id = ?"));
        assertTrue(insCheck.sql.contains("name = ?"));
        assertEquals(2, insCheck.values.size());

        // Regression: literal-only UPDATE SET name = 'Updated' WHERE id = ? must verify as changed
        BoundSqlResult litUpd = new BoundSqlResult();
        litUpd.sql = "UPDATE users SET name = 'Updated' WHERE id = ?";
        litUpd.values.add(10);
        JsonArray cols = new JsonArray();
        cols.add(jo("name", "ID", "type", "INT", "jdbcType", Types.INTEGER));
        cols.add(jo("name", "NAME", "type", "VARCHAR", "jdbcType", Types.VARCHAR));
        JsonArray preRows = new JsonArray();
        JsonArray pr = new JsonArray();
        pr.add(10);
        pr.add("Alice");
        preRows.add(pr);
        JsonArray postRows = new JsonArray();
        JsonArray po = new JsonArray();
        po.add(10);
        po.add("Updated");
        postRows.add(po);
        JsonObject pre = jo("columns", cols, "rows", preRows, "count", 1, "truncated", false);
        JsonObject post = jo("columns", cols, "rows", postRows, "count", 1, "truncated", false);
        assertTrue(verifier.updateVerified(litUpd, pre, post, 1));
    }

    @Test
    void jdbcConnectionManagerMaxPoolSizeIsExpandedTo16() {
        com.dbmigration.tester.service.JdbcConnectionManager mgr =
                new com.dbmigration.tester.service.JdbcConnectionManager(null, null, null, null);
        try {
            assertEquals(16, mgr.getMaxIdlePerSource());
        } finally {
            mgr.shutdown();
        }
    }
}
