package com.dbmigration.tester;

import static org.junit.jupiter.api.Assertions.*;

import com.dbmigration.tester.engine.MyBatisSqlRenderer;
import com.dbmigration.tester.engine.SqlClassifier;
import com.dbmigration.tester.util.OgnlSafetyGuard;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SqlClassifierAndOgnlTest {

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
    void blocksUnsafeOgnlExpressionsAndAllowsSafeDynamicTags() {
        assertDoesNotThrow(
                () ->
                        OgnlSafetyGuard.validateScript(
                                "<script>SELECT * FROM users WHERE 1=1 <if test=\"status != null and status != ''\">AND status = #{status}</if></script>"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        OgnlSafetyGuard.validateScript(
                                "<script>SELECT 1 <if test=\"@java.lang.Runtime@getRuntime().exec('calc')\">AND 1=1</if></script>"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        OgnlSafetyGuard.validateScript(
                                "<script>SELECT 1 <if test=\"''.getClass().forName('java.lang.Runtime')\">AND 1=1</if></script>"));
        // Regression: unescaped '>' inside XML attribute must not bypass OgnlSafetyGuard
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        OgnlSafetyGuard.validateScript(
                                "<script>SELECT 1 <if test=\"1 > 0 and @java.lang.Math@abs(-1) == 1\">AND 1=1</if></script>"));
        // Regression: OGNL bean-property .class reflection bypass must be blocked
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        OgnlSafetyGuard.validateScript(
                                "<script>SELECT 1 <if test=\"''.class.declaredMethods != null\">AND 1=1</if></script>"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        OgnlSafetyGuard.validateScript(
                                "<script>SELECT 1 <if test=\"''['class'].name != null\">AND 1=1</if></script>"));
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
