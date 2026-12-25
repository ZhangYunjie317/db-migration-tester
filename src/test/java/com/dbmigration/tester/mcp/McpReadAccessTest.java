package com.dbmigration.tester.mcp;

import static com.dbmigration.tester.util.JsonUtil.*;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class McpReadAccessTest {
  @Test void requiresCredentialSourceCaseAndField() {
    String token = id();
    JsonObject c = jo("id", "c", "source", "a");
    McpReadAccess access = new McpReadAccess(token,
        jo("a", jo("cases", jo("c", Collections.singletonList("code")))).toString());
    assertThrows(IllegalArgumentException.class, () -> access.authorize(null, c));
    assertThrows(IllegalArgumentException.class, () -> access.authorize(token, jo("source", "b")));
    JsonObject policy = access.authorize(token, c);
    JsonObject params = jo("code", 7, "other", "private");
    assertEquals(jo("code", 7), access.filter(policy, c, params));
    assertThrows(IllegalArgumentException.class, () -> access.filter(policy, jo("id", "z"), params));
  }
}
