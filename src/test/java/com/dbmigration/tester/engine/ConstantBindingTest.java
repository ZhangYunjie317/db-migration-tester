package com.dbmigration.tester.engine;

import static org.junit.jupiter.api.Assertions.*;
import com.dbmigration.tester.model.BoundSqlResult;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

class ConstantBindingTest {
  @Test void onlyConfiguredValuesBecomeBindings() {
    MyBatisSqlRenderer renderer = new MyBatisSqlRenderer("{\"example.Kind@OPEN\":\"A'B\"}");
    JsonObject params = new JsonObject();
    params.addProperty("code", 7);
    BoundSqlResult result = renderer.render(
        "SELECT * FROM t WHERE kind='${@example.Kind@OPEN}' AND code=#{code}", params);
    assertEquals("SELECT * FROM t WHERE kind=? AND code=?", result.sql);
    assertEquals("A'B", result.values.get(0));
    assertEquals(1, params.size());
    SqlParameterSampler.Plan plan = new SqlParameterSampler.Plan(result);
    assertEquals("A'B", plan.sample.values.get(0));
    assertEquals("code", plan.names.get(0));
    assertThrows(IllegalArgumentException.class,
        () -> renderer.render("SELECT ${@example.Kind@UNKNOWN}", params));
    assertThrows(IllegalArgumentException.class, () -> renderer.render("SELECT ${expr}", params));
  }
}
