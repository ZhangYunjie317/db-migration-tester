package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbmigration.tester.service.JdbcConnectionManager;
import com.google.gson.JsonObject;
import java.sql.*;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class McpProbeTest {
  @Test void onlyApprovedProjectionAndBoundFilters() throws Exception {
    JdbcConnectionManager manager = mock(JdbcConnectionManager.class);
    JsonObject policy = jo("tables", jo("demo.t", Arrays.asList("code", "kind")));
    JsonObject c = jo("source", "a", "oldScript", "SELECT code FROM t");
    for (String sql : Arrays.asList("DELETE FROM demo.t", "SELECT * FROM demo.t",
        "SELECT secret FROM demo.t", "SELECT code FROM demo.other",
        "SELECT code FROM demo.t WHERE secret = ?", "SELECT code FROM demo.t FOR UPDATE",
        "SELECT code FROM demo.t; DELETE FROM demo.t", "SELECT f(code) FROM demo.t",
        "SELECT code FROM demo.t WHERE code = ? OR kind = ?")) {
      assertThrows(IllegalArgumentException.class, () -> McpProbe.query(manager, c, policy, jo("sql", sql)));
    }
    verifyNoInteractions(manager);
    try (Connection con = DriverManager.getConnection("jdbc:h2:mem:" + id());
        Statement st = con.createStatement()) {
      st.execute("CREATE SCHEMA demo");
      st.execute("CREATE TABLE demo.t(code VARCHAR(10),kind VARCHAR(10))");
      st.execute("INSERT INTO demo.t VALUES ('007','active'), ('008','active')");
      when(manager.connect("a")).thenReturn(con);
      JsonObject response = McpProbe.query(manager, c, policy,
          jo("sql", "SELECT code FROM demo.t WHERE kind = ? AND code IS NOT NULL",
              "args", Arrays.asList("active"), "limit", 1));
      assertEquals(1, n(response, "count", 0));
      assertEquals("007", s(arr(response, "rows").get(0).getAsJsonObject(), "code"));
    }
  }
}
