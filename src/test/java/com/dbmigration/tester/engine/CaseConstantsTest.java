package com.dbmigration.tester.engine;

import static com.dbmigration.tester.util.JsonUtil.jo;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class CaseConstantsTest {
  @Test void scopedValuesAreBoundAndNeverLeak() {
    MyBatisSqlRenderer r = new MyBatisSqlRenderer("{}");
    String sql = "select '${@demo.C@STATUS}' from dual";
    assertEquals("select ? from dual", r.render(sql, jo("_constants", jo("demo.C@STATUS", "A"))).sql);
    assertThrows(IllegalArgumentException.class, () -> r.render(sql, jo()));
  }
}
