package com.dbmigration.tester.mcp;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class McpSanitizerAndProtocolTest {

  @Test
  void sanitizesSensitiveLiteralsAndExtractsErrorCodes() {
    String raw =
        "org.opengauss.util.PSQLException: ERROR: duplicate key value violates unique constraint \"uk_acct\"\n"
            + "  Detail: Key (acct_no, cust_name)=(6222021234567890, 'ZhangSan') already exists on jdbc:opengauss://10.10.20.30:5432/db\n"
            + "    at org.opengauss.core.v3.QueryExecutorImpl.receiveErrorResponse(QueryExecutorImpl.java:2500)";

    String sanitized = McpBridgeService.sanitizeError(raw);
    assertFalse(sanitized.contains("6222021234567890"), "Account number must be masked");
    assertFalse(sanitized.contains("ZhangSan"), "String literal must be masked");
    assertFalse(sanitized.contains("10.10.20.30"), "IP address must be masked");
    assertFalse(sanitized.contains("jdbc:opengauss"), "JDBC URL must be masked");
    assertFalse(sanitized.contains("QueryExecutorImpl"), "Stack trace must be stripped");
    assertTrue(sanitized.contains("<NUM>"));
    assertTrue(sanitized.contains("'<STR>'"));
    assertTrue(sanitized.contains("<JDBC_URL>"));

    String oraErr = "java.sql.SQLSyntaxErrorException: ORA-00904: \"CUST_FLAG\": invalid identifier";
    assertEquals("ORA-00904", McpBridgeService.extractErrorCode(oraErr));
    assertEquals("字段或映射", McpBridgeService.classify(oraErr, "执行失败", ""));
    assertTrue(McpBridgeService.sanitizeError(oraErr).contains("ORA-00904"));
    assertTrue(McpBridgeService.sanitizeError(oraErr).contains("CUST_FLAG"));
  }

  @Test
  void classifiesGaussAndOracleMigrationErrorsAccurately() {
    assertEquals(
        "函数不兼容",
        McpBridgeService.classify(
            "ERROR: function nvl2(character varying, unknown, unknown) does not exist",
            "执行失败",
            ""));
    assertEquals(
        "日期或时间参数",
        McpBridgeService.classify("ORA-01861: literal does not match format string", "执行失败", ""));
    assertEquals(
        "表、Schema 或权限",
        McpBridgeService.classify("ORA-00942: table or view does not exist", "执行失败", ""));
    assertEquals(
        "数据类型或隐式转换",
        McpBridgeService.classify("ERROR: operator does not exist: integer = character varying", "执行失败", ""));
    assertEquals(
        "SQL 语法差异",
        McpBridgeService.classify("ORA-00933: SQL command not properly ended", "执行失败", ""));
    assertEquals(
        "执行超时",
        McpBridgeService.classify("Statement cancelled due to timeout", "执行失败", ""));
    assertEquals(
        "数据或结构差异",
        McpBridgeService.classify("", "数据差异", "行数不同"));
  }
}
