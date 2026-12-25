package com.dbmigration.tester;

import static com.dbmigration.tester.util.JsonUtil.arr;
import static com.dbmigration.tester.util.JsonUtil.b;
import static com.dbmigration.tester.util.JsonUtil.jo;
import static com.dbmigration.tester.util.JsonUtil.n;
import static com.dbmigration.tester.util.JsonUtil.obj;
import static com.dbmigration.tester.util.JsonUtil.s;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dbmigration.tester.config.MigrationProperties;
import com.dbmigration.tester.engine.DmlVerifier;
import com.dbmigration.tester.engine.ResultComparator;
import com.dbmigration.tester.engine.ResultComparator.CompareOptions;
import com.dbmigration.tester.engine.SqlParameterSampler;
import com.dbmigration.tester.model.BoundSqlResult;
import com.dbmigration.tester.service.HttpTestService;
import com.dbmigration.tester.service.StateService;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

class HttpAndAdvancedCompareTest {

    @Test
    void httpNestedIgnorePathsFieldDiffsAndBatchRunWorkEndToEnd() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/oracle/orders",
                ex -> {
                    byte[] body =
                            ("{\"code\":200,\"data\":{\"traceId\":\"diff-1\",\"amount\":100,"
                                            + "\"items\":[{\"id\":1,\"ts\":\"t1\"}]}}")
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
        server.createContext(
                "/gauss/orders",
                ex -> {
                    byte[] body =
                            ("{\"code\":200,\"data\":{\"traceId\":\"diff-2\",\"amount\":100,"
                                            + "\"items\":[{\"id\":1,\"ts\":\"t2\"}]}}")
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
        server.createContext(
                "/oracle/ping",
                ex -> {
                    byte[] body = "{\"code\":200,\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
        server.createContext(
                "/gauss/ping",
                ex -> {
                    byte[] body = "{\"code\":200,\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
        server.start();

        final Map<String, JsonObject> apiStore = new ConcurrentHashMap<String, JsonObject>();
        StateService mockState = mock(StateService.class);
        when(mockState.getItem(eq("apis"), anyString()))
                .thenAnswer(
                        new Answer<JsonObject>() {
                            @Override
                            public JsonObject answer(InvocationOnMock inv) {
                                String id = inv.getArgument(1);
                                JsonObject found = apiStore.get(id);
                                if (found == null) {
                                    throw new IllegalArgumentException("记录不存在: apis");
                                }
                                return found.deepCopy();
                            }
                        });
        when(mockState.listItems(eq("apis")))
                .thenAnswer(
                        new Answer<List<JsonObject>>() {
                            @Override
                            public List<JsonObject> answer(InvocationOnMock inv) {
                                List<JsonObject> list = new ArrayList<JsonObject>();
                                for (JsonObject v : apiStore.values()) {
                                    list.add(v.deepCopy());
                                }
                                return list;
                            }
                        });
        doAnswer(
                        new Answer<Void>() {
                            @Override
                            public Void answer(InvocationOnMock inv) {
                                JsonObject updated = inv.getArgument(0);
                                apiStore.put(s(updated, "id"), updated.deepCopy());
                                return null;
                            }
                        })
                .when(mockState)
                .putApiDirect(any(JsonObject.class));

        HttpTestService httpTestService = new HttpTestService(new MigrationProperties(), mockState);
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            // 1. With nested ignore paths: data.traceId, data.items[].ts -> 响应一致 (no confirm needed!)
            apiStore.put(
                    "api-ignored",
                    jo(
                            "id", "api-ignored",
                            "method", "GET",
                            "path", "/orders",
                            "oracleBase", base + "/oracle",
                            "gaussBase", base + "/gauss",
                            "ignore", "data.traceId, data.items[].ts",
                            "headers", new JsonObject()));
            JsonObject ignoredRun =
                    httpTestService.apiRun(jo("id", "api-ignored"));
            assertEquals("响应一致", s(ignoredRun, "status"), ignoredRun.toString());
            assertFalse(obj(ignoredRun, "comparison").has("fieldDiffs"));

            // 2. Without ignore paths -> 响应差异 with structured comparison.fieldDiffs (no confirm needed!)
            apiStore.put(
                    "api-diff",
                    jo(
                            "id", "api-diff",
                            "method", "GET",
                            "path", "/orders",
                            "oracleBase", base + "/oracle",
                            "gaussBase", base + "/gauss",
                            "ignore", "",
                            "headers", new JsonObject()));
            JsonObject diffRun = httpTestService.apiRun(jo("id", "api-diff"));
            assertEquals("响应差异", s(diffRun, "status"), diffRun.toString());
            JsonArray diffs = arr(obj(diffRun, "comparison"), "fieldDiffs");
            assertEquals(2, diffs.size(), diffs.toString());
            Set<String> diffPaths = new HashSet<String>();
            for (int i = 0; i < diffs.size(); i++) {
                diffPaths.add(s(diffs.get(i).getAsJsonObject(), "path"));
            }
            assertTrue(diffPaths.contains("data.traceId"), "Missing data.traceId in " + diffPaths);
            assertTrue(diffPaths.contains("data.items[0].ts"), "Missing data.items[0].ts in " + diffPaths);

            // 3. apiBatchRun across multiple API cases (no confirm needed!)
            apiStore.put(
                    "api-ping",
                    jo(
                            "id", "api-ping",
                            "method", "GET",
                            "path", "/ping",
                            "oracleBase", base + "/oracle",
                            "gaussBase", base + "/gauss",
                            "headers", new JsonObject()));
            JsonArray batchIds = new JsonArray();
            batchIds.add("api-ignored");
            batchIds.add("api-diff");
            batchIds.add("api-ping");
            JsonObject batchResp =
                    httpTestService.apiBatchRun(jo("ids", batchIds));
            assertEquals(3, n(batchResp, "total", -1));
            assertEquals(2, n(batchResp, "passed", -1));
            assertEquals(1, n(batchResp, "diff", -1));
            assertEquals(0, n(batchResp, "failed", -1));
            assertEquals(3, arr(batchResp, "results").size());
        } finally {
            httpTestService.shutdown();
            server.stop(0);
        }
    }

    @Test
    void resultComparatorOptionsAlignUnorderedTruncatedAndColumnMetaDiffs() {
        ResultComparator comparator = new ResultComparator();

        // 1. emptyStringAsNull
        JsonObject oraEmpty =
                resultSet(
                        Arrays.asList(col("ID", "NUMBER", Types.NUMERIC, 10, 0), col("REMARK", "VARCHAR2", Types.VARCHAR, 64, 0)),
                        Arrays.asList(row(1, null)),
                        false);
        JsonObject gauEmpty =
                resultSet(
                        Arrays.asList(col("ID", "BIGINT", Types.BIGINT, 19, 0), col("REMARK", "VARCHAR", Types.VARCHAR, 64, 0)),
                        Arrays.asList(row(1, "")),
                        false);
        JsonObject strictEmpty = comparator.compare(oraEmpty, gauEmpty, true, CompareOptions.defaults());
        assertFalse(b(strictEmpty, "rowsEqual"));
        assertTrue(b(strictEmpty, "emptyNullOnly"));
        assertEquals("数据差异", s(strictEmpty, "status"));
        assertTrue(b(strictEmpty, "structureEqual"));
        assertFalse(b(strictEmpty, "rawStructureEqual"));
        JsonArray metaDiffs = arr(strictEmpty, "columnMetaDiffs");
        assertTrue(metaDiffs.size() >= 1);
        assertEquals("ID", s(metaDiffs.get(0).getAsJsonObject(), "column"));
        assertEquals(10, n(metaDiffs.get(0).getAsJsonObject(), "oraclePrecision", -1));
        assertEquals(19, n(metaDiffs.get(0).getAsJsonObject(), "gaussPrecision", -1));

        JsonObject lenientEmpty =
                comparator.compare(oraEmpty, gauEmpty, true, CompareOptions.defaults().emptyStringAsNull(true));
        assertTrue(b(lenientEmpty, "rowsEqual"));
        assertEquals("测试通过", s(lenientEmpty, "status"));

        // 2. ignoreMidnightTime
        JsonObject oraDate =
                resultSet(
                        Arrays.asList(col("ID", "INT", Types.INTEGER, 10, 0), col("BIZ_DATE", "DATE", Types.DATE, 10, 0)),
                        Arrays.asList(row(1, "2025-05-01")),
                        false);
        JsonObject gauDate =
                resultSet(
                        Arrays.asList(col("ID", "INT", Types.INTEGER, 10, 0), col("BIZ_DATE", "TIMESTAMP", Types.TIMESTAMP, 19, 0)),
                        Arrays.asList(row(1, "2025-05-01 00:00:00.0")),
                        false);
        assertFalse(b(comparator.compare(oraDate, gauDate, true, CompareOptions.defaults()), "rowsEqual"));
        assertTrue(
                b(
                        comparator.compare(
                                oraDate,
                                gauDate,
                                true,
                                CompareOptions.defaults().ignoreMidnightTime(true)),
                        "rowsEqual"));

        // 3. numericTolerance (ordered & unordered)
        JsonObject oraNum =
                resultSet(
                        Arrays.asList(col("ID", "INT", Types.INTEGER, 10, 0), col("AMT", "NUMBER", Types.DECIMAL, 12, 4)),
                        Arrays.asList(row(1, 100.001), row(2, 200.005)),
                        false);
        JsonObject gauNum =
                resultSet(
                        Arrays.asList(col("ID", "INT", Types.INTEGER, 10, 0), col("AMT", "NUMERIC", Types.DECIMAL, 12, 4)),
                        Arrays.asList(row(2, 200.009), row(1, 100.002)),
                        false);
        CompareOptions tol = CompareOptions.defaults().numericTolerance(new BigDecimal("0.01"));
        assertTrue(b(comparator.compare(oraNum, gauNum, false, tol), "rowsEqual"));
        assertFalse(
                b(
                        comparator.compare(
                                oraNum,
                                gauNum,
                                false,
                                CompareOptions.defaults().numericTolerance(new BigDecimal("0.0001"))),
                        "rowsEqual"));

        // 4. ignoreColumns + align() honoring all options together
        List<JsonObject> cols =
                Arrays.asList(
                        col("ID", "INT", Types.INTEGER, 10, 0),
                        col("REMARK", "VARCHAR", Types.VARCHAR, 64, 0),
                        col("BIZ_DATE", "DATE", Types.DATE, 10, 0),
                        col("AMT", "DECIMAL", Types.DECIMAL, 12, 4),
                        col("UPDATED_AT", "TIMESTAMP", Types.TIMESTAMP, 19, 0));
        JsonObject leftAll =
                resultSet(
                        cols,
                        Arrays.asList(row(10, null, "2025-05-01", 50.001, "2025-05-01 09:00:00")),
                        false);
        JsonObject rightAll =
                resultSet(
                        cols,
                        Arrays.asList(row(10, "", "2025-05-01 00:00:00", 50.004, "2025-05-01 11:30:00")),
                        false);
        CompareOptions allOpts =
                CompareOptions.defaults()
                        .emptyStringAsNull(true)
                        .ignoreMidnightTime(true)
                        .numericTolerance(new BigDecimal("0.01"))
                        .addIgnoreColumn("updated_at");

        assertTrue(b(comparator.compare(leftAll, rightAll, true, allOpts), "rowsEqual"));

        JsonObject alignedStrict = comparator.align(leftAll, rightAll, "ID", CompareOptions.defaults());
        assertEquals(1, n(alignedStrict, "diffs", -1));
        assertEquals(4, arr(arr(alignedStrict, "pairs").get(0).getAsJsonObject(), "fields").size());

        JsonObject alignedWithOpts = comparator.align(leftAll, rightAll, "ID", allOpts);
        assertEquals(0, n(alignedWithOpts, "diffs", -1));
        assertEquals(0, arr(arr(alignedWithOpts, "pairs").get(0).getAsJsonObject(), "fields").size());

        // 5. unorderedTruncated warning when truncated=true and ordered=false
        JsonObject truncLeft = resultSet(Arrays.asList(col("ID", "INT", Types.INTEGER, 10, 0)), Arrays.asList(row(1)), true);
        JsonObject truncRight = resultSet(Arrays.asList(col("ID", "INT", Types.INTEGER, 10, 0)), Arrays.asList(row(1)), true);
        JsonObject unordTrunc = comparator.compare(truncLeft, truncRight, false, CompareOptions.defaults());
        assertTrue(b(unordTrunc, "unorderedTruncated"));
        assertFalse(s(unordTrunc, "warning").isEmpty());
        JsonObject ordTrunc = comparator.compare(truncLeft, truncRight, true, CompareOptions.defaults());
        assertFalse(b(ordTrunc, "unorderedTruncated"));
    }

    @Test
    void dmlVerifierSupportsTableAliasesForUpdateAndDelete() {
        DmlVerifier verifier = new DmlVerifier();

        BoundSqlResult upd = new BoundSqlResult();
        upd.sql = "UPDATE orders o SET o.status = ? WHERE o.id = ?";
        upd.values.add("PAID");
        upd.values.add(1001);
        upd.types.add(Types.VARCHAR);
        upd.types.add(Types.INTEGER);

        BoundSqlResult updVerify = verifier.verifyBound(upd);
        assertNotNull(updVerify);
        assertEquals("SELECT * FROM orders o WHERE o.id = ?", updVerify.sql);
        assertEquals(1, updVerify.values.size());
        assertEquals(1001, updVerify.values.get(0));

        JsonObject pre =
                resultSet(
                        Arrays.asList(col("ID", "INT", Types.INTEGER, 10, 0), col("STATUS", "VARCHAR", Types.VARCHAR, 20, 0)),
                        Arrays.asList(row(1001, "NEW")),
                        false);
        JsonObject post =
                resultSet(
                        Arrays.asList(col("ID", "INT", Types.INTEGER, 10, 0), col("STATUS", "VARCHAR", Types.VARCHAR, 20, 0)),
                        Arrays.asList(row(1001, "PAID")),
                        false);
        assertTrue(verifier.updateVerified(upd, pre, post, 1));

        BoundSqlResult del = new BoundSqlResult();
        del.sql = "DELETE FROM orders o WHERE o.id = ?";
        del.values.add(1001);
        del.types.add(Types.INTEGER);

        BoundSqlResult delVerify = verifier.verifyBound(del);
        assertNotNull(delVerify);
        assertEquals("SELECT * FROM orders o WHERE o.id = ?", delVerify.sql);
        assertEquals(1, delVerify.values.size());
        assertEquals(1001, delVerify.values.get(0));
    }

    @Test
    void sqlParameterSamplerPlanHandlesCteRownumQuotedIdentifiersJoinAndAliasedDml() {
        // 1. WITH CTE
        BoundSqlResult cte = new BoundSqlResult();
        cte.sql =
                "WITH active_orders AS (SELECT id, user_id FROM orders WHERE status = 1) "
                        + "SELECT id FROM active_orders WHERE user_id = ?";
        cte.names.add("userId");
        SqlParameterSampler.Plan ctePlan = new SqlParameterSampler.Plan(cte);
        assertEquals(1, ctePlan.names.size());
        assertEquals("userId", ctePlan.names.get(0));
        assertTrue(ctePlan.sample.sql.startsWith("WITH active_orders AS"));
        assertTrue(ctePlan.sample.sql.contains("SELECT user_id FROM active_orders"));

        // 2. ROWNUM <= ?
        BoundSqlResult rn = new BoundSqlResult();
        rn.sql = "SELECT id FROM orders WHERE status = 1 AND ROWNUM <= ?";
        rn.names.add("maxRows");
        SqlParameterSampler.Plan rnPlan = new SqlParameterSampler.Plan(rn);
        assertTrue(rnPlan.defaults.containsKey("maxRows"));
        assertEquals(20, rnPlan.defaults.get("maxRows").getAsInt());

        // 3. Quoted identifiers
        BoundSqlResult quoted = new BoundSqlResult();
        quoted.sql = "SELECT \"id\" FROM \"orders\" WHERE \"user_id\" = ?";
        quoted.names.add("userId");
        SqlParameterSampler.Plan quotedPlan = new SqlParameterSampler.Plan(quoted);
        assertEquals(1, quotedPlan.names.size());
        assertEquals("\"user_id\"", quotedPlan.cols.get(0));
        assertTrue(quotedPlan.sample.sql.contains("FROM \"orders\""));

        // 4. JOIN
        BoundSqlResult join = new BoundSqlResult();
        join.sql =
                "SELECT o.id FROM orders o JOIN users u ON o.user_id = u.id "
                        + "WHERE u.dept_id = ? AND o.amount >= ?";
        join.names.add("deptId");
        join.names.add("minAmount");
        SqlParameterSampler.Plan joinPlan = new SqlParameterSampler.Plan(join);
        assertEquals(Arrays.asList("deptId", "minAmount"), joinPlan.names);
        assertTrue(joinPlan.sample.sql.contains("JOIN users u ON o.user_id = u.id"));

        // 5. Aliased UPDATE
        BoundSqlResult aliasedUpd = new BoundSqlResult();
        aliasedUpd.sql = "UPDATE orders o SET o.status = ? WHERE o.id = ?";
        aliasedUpd.names.add("status");
        aliasedUpd.names.add("orderId");
        SqlParameterSampler.Plan updPlan = new SqlParameterSampler.Plan(aliasedUpd);
        assertEquals(Arrays.asList("orderId"), updPlan.names);
        assertEquals(Arrays.asList("o.id"), updPlan.cols);
        assertTrue(updPlan.sample.sql.contains("FROM orders o WHERE"));

        // 6. Aliased DELETE
        BoundSqlResult aliasedDel = new BoundSqlResult();
        aliasedDel.sql = "DELETE FROM orders o WHERE o.id = ?";
        aliasedDel.names.add("orderId");
        SqlParameterSampler.Plan delPlan = new SqlParameterSampler.Plan(aliasedDel);
        assertEquals(Arrays.asList("orderId"), delPlan.names);
        assertEquals(Arrays.asList("o.id"), delPlan.cols);
        assertTrue(delPlan.sample.sql.contains("FROM orders o WHERE"));
    }

    private static JsonObject col(String name, String type, int jdbcType, int precision, int scale) {
        return jo(
                "name", name,
                "type", type,
                "jdbcType", jdbcType,
                "precision", precision,
                "scale", scale);
    }

    private static JsonArray row(Object... values) {
        JsonArray arr = new JsonArray();
        for (Object v : values) {
            if (v == null) {
                arr.add(JsonNull.INSTANCE);
            } else if (v instanceof Number) {
                arr.add((Number) v);
            } else if (v instanceof Boolean) {
                arr.add((Boolean) v);
            } else {
                arr.add(v.toString());
            }
        }
        return arr;
    }

    private static JsonObject resultSet(List<JsonObject> columns, List<JsonArray> rows, boolean truncated) {
        JsonArray colsArr = new JsonArray();
        for (JsonObject c : columns) {
            colsArr.add(c);
        }
        JsonArray rowsArr = new JsonArray();
        for (JsonArray r : rows) {
            rowsArr.add(r);
        }
        return jo("columns", colsArr, "rows", rowsArr, "count", rows.size(), "truncated", truncated);
    }
}
