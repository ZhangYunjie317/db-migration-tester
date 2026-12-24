package com.dbmigration.tester.model;

import com.dbmigration.tester.util.JsonUtil;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class BoundSqlResult {

  public String sql;
  public List<Object> values = new ArrayList<Object>();
  public List<String> names = new ArrayList<String>();
  public Set<String> missing = new LinkedHashSet<String>();
  public List<Integer> types = new ArrayList<Integer>();

  public JsonObject toJson() {
    return JsonUtil.jo("sql", sql, "values", values, "names", names, "jdbcTypes", types);
  }
}
