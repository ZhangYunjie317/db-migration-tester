package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.jo;
import static org.junit.jupiter.api.Assertions.*;

import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlParameterSampler.Plan;
import com.dbmigration.tester.model.BoundSqlResult;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SqlClassifierAndOgnlTest {
    @Test
    void samplingDiagnosticIdentifiesBindWithoutValues() {
        BoundSqlResult bound = new BoundSqlResult();
        bound.sql = "SELECT * FROM t WHERE custom_fn(code,'private') = ?";
        bound.names.add("accountCode");
        String hint = assertThrows(IllegalArgumentException.class, () -> new Plan(bound)).getMessage();
        assertTrue(hint.contains("accountCode") && hint.contains("custom_fn"));
        assertFalse(hint.contains("private"));
    }


    @Test
    void samplingPreservesNestedFiltersAndRejectsAmbiguousRewrites() {
        BoundSqlResult bound = new BoundSqlResult();
        bound.names.add("lo");
        bound.names.add("hi");
        bound.sql = "SELECT * FROM t WHERE id BETWEEN ? AND ? AND note='-- AND /*x*/' "
                + "AND id IN (SELECT id FROM log WHERE x=1 AND y=2 GROUP BY id) ORDER BY id";
        Plan plan = new Plan(bound);
        assertEquals(2, plan.names.size());
        assertTrue(plan.sample.sql.contains("note='-- AND /*x*/'"));
        assertTrue(plan.sample.sql.contains("x=1 AND y=2 GROUP BY id"));
        assertFalse(plan.sample.sql.contains("ORDER BY"));
        for (String unsafe : new String[] {
                "SELECT * FROM t WHERE a=? OR b=1",
                "SELECT * FROM t WHERE a=?; DELETE FROM t",
                "SELECT * FROM t a WHERE NOT EXISTS (SELECT 1 FROM u b WHERE b.id=a.id AND b.x=?)",
                "SELECT * FROM t a WHERE EXISTS (SELECT 1 FROM u b WHERE b.x=?)"}) {
            bound.sql = unsafe;
            assertThrows(IllegalArgumentException.class, () -> new Plan(bound));
        }
    }

    @Test
    void allowsSemicolonInsideStringLiteralsAndBlocksMultiStatement() {
        assertEquals(
                "SELECT",
                SqlClassifier.kind("SELECT LISTAGG(name, ';') FROM users WHERE remark = 'a;b'"));
        assertThrows(
                IllegalArgumentException.class,
                () -> SqlClassifier.kind("SELECT 1 FROM users; DROP TABLE users"));
    }

    @Test
    void handlesCommentsAndLiteralsInSelectAndWhereDetection() {
        assertEquals(
                "SELECT",
                SqlClassifier.kind("/* INTO comment */ SELECT id, 'INTO' AS label FROM users"));
        assertThrows(
                IllegalArgumentException.class,
                () -> SqlClassifier.kind("SELECT id INTO tmp_tbl FROM users"));
        assertThrows(
                IllegalArgumentException.class,
                () -> SqlClassifier.kind("SELECT id FROM users FOR UPDATE"));
        assertThrows(
                IllegalArgumentException.class,
                () -> SqlClassifier.kind("SELECT id FROM users FOR SHARE"));

        assertFalse(SqlClassifier.hasWhereClause("UPDATE users SET status = 1 -- WHERE id = 1"));
        assertFalse(SqlClassifier.hasWhereClause("UPDATE users SET somewhere = 1"));
        assertTrue(SqlClassifier.hasWhereClause("UPDATE users SET status = 1 WHERE id = 1"));
    }

    @Test
    void allowsReadOnlyCteAndBlocksWritableCte() {
        assertEquals(
                "SELECT",
                SqlClassifier.kind("WITH active AS (SELECT id FROM users WHERE status = 1) SELECT * FROM active"));
        assertThrows(
                IllegalArgumentException.class,
                () -> SqlClassifier.kind("WITH d AS (DELETE FROM users RETURNING id) SELECT * FROM d"));
    }

    @Test
    void rendersDynamicIfExpressionsWithBenignKeywordsWithoutFalsePositives() {
        MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
        String script =
                "<script>SELECT id, status, pay_method FROM orders WHERE 1=1 "
                        + "<if test=\"newStatus != null and newStatus != ''\">AND status = #{newStatus}</if> "
                        + "<if test=\"payMethod != null and payMethod == 'Method'\">AND pay_method = #{payMethod}</if> "
                        + "<if test=\"orderType == 'new'\">AND flag = #{newFlag}</if>"
                        + "</script>";

        BoundSqlResult rendered =
                renderer.render(
                        script,
                        jo(
                                "newStatus", "ACTIVE",
                                "payMethod", "Method",
                                "orderType", "new",
                                "newFlag", 1));

        assertTrue(rendered.sql.contains("AND status = ?"), rendered.sql);
        assertTrue(rendered.sql.contains("AND pay_method = ?"), rendered.sql);
        assertTrue(rendered.sql.contains("AND flag = ?"), rendered.sql);
        assertEquals(3, rendered.names.size());
        assertEquals("ACTIVE", rendered.values.get(0));
        assertEquals("Method", rendered.values.get(1));
        assertEquals(1, ((Number) rendered.values.get(2)).intValue());

        Set<String> extracted = renderer.extractParamNames(script);
        assertTrue(extracted.contains("newStatus"));
        assertTrue(extracted.contains("payMethod"));
        assertTrue(extracted.contains("orderType"));
        assertTrue(extracted.contains("newFlag"));
        assertFalse(extracted.contains("new"));
    }

    @Test
    void extractsForeachCollectionAndYodaConditionParams() {
        MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
        Set<String> names =
                renderer.extractParamNames(
                        "<script>SELECT * FROM users WHERE 1=1 "
                                + "<if test=\"null != status\">AND status = #{status}</if> "
                                + "<foreach collection=\"userIds\" item=\"uid\" open=\"AND id IN (\" separator=\",\" close=\")\">#{uid}</foreach>"
                                + "</script>");
        assertTrue(names.contains("status"));
        assertTrue(names.contains("userIds"));
    }
}
