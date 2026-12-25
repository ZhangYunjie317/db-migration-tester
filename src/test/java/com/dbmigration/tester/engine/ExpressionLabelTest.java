package com.dbmigration.tester.engine;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class ExpressionLabelTest {
  @Test void aliasesAndNamedColumnsStayStrict() {
    assertTrue(ResultComparator.anonymousExpression("select min(nvl(a,b)) from demo"));
    assertTrue(ResultComparator.anonymousExpression("select count(*)-1 from demo"));
    assertFalse(ResultComparator.anonymousExpression("select min(a) as balance from demo"));
    assertFalse(ResultComparator.anonymousExpression("select a from demo"));
    assertFalse(ResultComparator.anonymousExpression("select min(a),max(b) from demo"));
  }
}
