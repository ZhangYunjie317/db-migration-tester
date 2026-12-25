package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.DmlVerifier;
import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.engine.SqlParameterSampler.Plan;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.JdbcConnectionManager;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Set;
import java.util.UUID;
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
        assertFalse(hint.contains("validate_test_parameters"), "Hint must not leak MCP tool name: " + hint);
        assertTrue(hint.contains("请手动填写参数值 values"), hint);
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
        assertFalse(names.contains("uid"), "foreach item alias must be excluded: " + names);
    }

    @Test
    void extractsParamNamesExcludingForeachItemNestedPropsAndIndex() {
        MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();
        String script =
                "<script>SELECT * FROM orders WHERE tenant_id = #{tenantId} "
                        + "AND id IN <foreach collection=\"orderList\" item=\"ord\" index=\"idx\" open=\"(\" separator=\",\" close=\")\">"
                        + "<if test=\"ord != null and ord.id != null and idx >= 0\">#{ord.id}</if>"
                        + "</foreach></script>";
        Set<String> names = renderer.extractParamNames(script);
        assertTrue(names.contains("tenantId"));
        assertTrue(names.contains("orderList"));
        assertFalse(names.contains("ord"), "foreach item must be excluded: " + names);
        assertFalse(names.contains("ord.id"), "foreach item.prop must be excluded: " + names);
        assertFalse(names.contains("idx"), "foreach index must be excluded: " + names);
    }

    @Test
    void samplingCondPatternHandlesColumnsContainingInLikeBetweenSubstrings() {
        MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();

        // =, >=, <=, >, <, IN (with and without space), LIKE, BETWEEN, ROWNUM, OR
        String sql =
                "SELECT * FROM biz_acct a WHERE "
                        + "a.KIND = #{kind} "
                        + "AND a.LOGIN = #{login} "
                        + "AND a.ORIGIN = #{origin} "
                        + "AND a.MIN_AMT >= #{minAmt} "
                        + "AND a.MAIN_ID IN (#{m1}, #{m2}) "
                        + "AND a.LINE_NO <= #{lineNo} "
                        + "AND a.PROVINCE LIKE #{prov} "
                        + "AND a.BEGIN_DATE BETWEEN #{startDt} AND #{endDt} "
                        + "AND (a.KIND = #{kindAlt} OR a.LOGIN = #{loginAlt}) "
                        + "AND ROWNUM <= #{rn}";
        JsonObject seed =
                jo(
                        "kind", "A",
                        "login", "u1",
                        "origin", "CN",
                        "minAmt", 10,
                        "m1", 1,
                        "m2", 2,
                        "lineNo", 5,
                        "prov", "ZJ",
                        "startDt", "2026-01-01",
                        "endDt", "2026-12-31",
                        "kindAlt", "B",
                        "loginAlt", "u2",
                        "rn", 20);
        BoundSqlResult bound = renderer.render(sql, seed);
        Plan plan = new Plan(bound);
        assertEquals(12, plan.names.size(), "Expected 12 sampled bind params: " + plan.names);
        assertTrue(plan.cols.contains("a.KIND"));
        assertTrue(plan.cols.contains("a.LOGIN"));
        assertTrue(plan.cols.contains("a.ORIGIN"));
        assertTrue(plan.cols.contains("a.MIN_AMT"));
        assertTrue(plan.cols.contains("a.MAIN_ID"));
        assertTrue(plan.cols.contains("a.LINE_NO"));
        assertTrue(plan.cols.contains("a.PROVINCE"));
        assertTrue(plan.cols.contains("a.BEGIN_DATE"));
        assertTrue(plan.defaults.containsKey("rn"));

        // EXISTS + IN without space before '('
        String existsSql =
                "SELECT * FROM biz_acct a WHERE a.KIND IN(#{k1},#{k2}) "
                        + "AND EXISTS (SELECT 1 FROM biz_login b WHERE b.main_id = a.main_id AND b.LOGIN = #{login})";
        Plan existsPlan = new Plan(renderer.render(existsSql, jo("k1", "A", "k2", "B", "login", "u1")));
        assertEquals(3, existsPlan.names.size());
        assertTrue(existsPlan.cols.contains("a.KIND"));
        assertTrue(existsPlan.cols.contains("b.LOGIN"));

        // <foreach> with MAIN_ID column
        String foreachSql =
                "<script>SELECT * FROM biz_acct WHERE MAIN_ID IN "
                        + "<foreach collection=\"mainIds\" item=\"mid\" open=\"(\" separator=\",\" close=\")\">#{mid}</foreach>"
                        + "</script>";
        JsonArray ids = new JsonArray();
        ids.add(100);
        BoundSqlResult foreachBound = renderer.render(foreachSql, jo("mainIds", ids));
        Plan foreachPlan = new Plan(foreachBound);
        assertEquals(1, foreachPlan.names.size());
        assertEquals("MAIN_ID", foreachPlan.cols.get(0));
    }

    @Test
    void unwrappedDynamicMyBatisTagsAutoWrapAndDuplicateForeachItemGivesClearHint() throws Exception {
        MyBatisSqlRenderer renderer = new MyBatisSqlRenderer();

        // Unwrapped <where>, <if>, <foreach>, <choose>, <trim> without <script>
        String unwrapped =
                "SELECT * FROM sample_tbl "
                        + "<where>"
                        + "<if test=\"kind != null\">AND KIND = #{kind}</if>"
                        + "<foreach collection=\"ids\" item=\"idItem\" open=\"AND MAIN_ID IN (\" separator=\",\" close=\")\">#{idItem}</foreach>"
                        + "<choose><when test=\"login != null\">AND LOGIN = #{login}</when></choose>"
                        + "<trim prefix=\"AND\">ORIGIN = #{origin}</trim>"
                        + "</where>";
        JsonArray arrIds = new JsonArray();
        arrIds.add(1);
        BoundSqlResult rendered =
                renderer.render(
                        unwrapped,
                        jo("kind", "K1", "ids", arrIds, "login", "alice", "origin", "HZ"));
        assertFalse(rendered.sql.contains("<foreach"), rendered.sql);
        assertFalse(rendered.sql.contains("<where"), rendered.sql);
        Plan unwrappedPlan = new Plan(rendered);
        assertEquals(4, unwrappedPlan.names.size());

        // End-to-end SqlParameterSampler.generate() for duplicate foreach item alias
        String dbA = "jdbc:h2:mem:smp_a_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        String dbZ = "jdbc:h2:mem:smp_z_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        try (Connection cA = DriverManager.getConnection(dbA);
                Connection cZ = DriverManager.getConnection(dbZ)) {
            for (Connection c : new Connection[] {cA, cZ}) {
                try (Statement st = c.createStatement()) {
                    st.execute("CREATE TABLE sample_tbl(KIND VARCHAR(16), ORIGIN VARCHAR(16), MAIN_ID INT, LOGIN VARCHAR(16))");
                    st.execute("INSERT INTO sample_tbl VALUES ('K1', 'HZ', 1, 'alice')");
                }
            }
            JdbcConnectionManager connMgr = mock(JdbcConnectionManager.class);
            StateService stateSvc = mock(StateService.class);
            when(stateSvc.getPresetDefaults(org.mockito.ArgumentMatchers.any())).thenReturn(new JsonObject());
            when(connMgr.connect("src")).thenAnswer(inv -> DriverManager.getConnection(dbA));
            when(connMgr.connect("tgt")).thenAnswer(inv -> DriverManager.getConnection(dbZ));

            SqlParameterSampler sampler =
                    new SqlParameterSampler(
                            new MigrationProperties(), renderer, new DmlVerifier(), connMgr, stateSvc);
            try {
                // 1. Duplicate foreach item alias "x" -> clear Chinese hint, no raw OGNL error
                String dupForeach =
                        "SELECT * FROM sample_tbl WHERE KIND IN "
                                + "<foreach collection=\"kinds\" item=\"x\" open=\"(\" separator=\",\" close=\")\">#{x}</foreach>"
                                + " AND ORIGIN IN "
                                + "<foreach collection=\"origins\" item=\"x\" open=\"(\" separator=\",\" close=\")\">#{x}</foreach>";
                JsonObject dupRes =
                        sampler.generate(
                                jo(
                                        "source", "src",
                                        "target", "tgt",
                                        "oldScript", dupForeach,
                                        "newScript", dupForeach,
                                        "params", new JsonObject()),
                                1,
                                null);
                JsonObject cand0 = arr(dupRes, "candidates").get(0).getAsJsonObject();
                assertFalse(b(cand0, "sampled"));
                assertTrue(
                        s(cand0, "note").contains("无法识别 foreach 元素 x，请为每个集合使用独立 item 名并传入数组"),
                        cand0.toString());

                // 2. Unwrapped <foreach> + KIND/LOGIN/MAIN_ID samples cleanly end-to-end
                String goodUnwrapped =
                        "SELECT * FROM sample_tbl WHERE KIND = #{kind} AND LOGIN = #{login} AND MAIN_ID IN "
                                + "<foreach collection=\"ids\" item=\"idItem\" open=\"(\" separator=\",\" close=\")\">#{idItem}</foreach>";
                JsonObject okRes =
                        sampler.generate(
                                jo(
                                        "source", "src",
                                        "target", "tgt",
                                        "oldScript", goodUnwrapped,
                                        "newScript", goodUnwrapped,
                                        "params", new JsonObject()),
                                1,
                                null);
                JsonObject okCand = arr(okRes, "candidates").get(0).getAsJsonObject();
                assertTrue(b(okCand, "sampled"), okRes.toString());
            } finally {
                sampler.shutdown();
            }
        }
    }
}
