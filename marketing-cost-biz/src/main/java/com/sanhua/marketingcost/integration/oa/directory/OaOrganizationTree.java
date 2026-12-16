package com.sanhua.marketingcost.integration.oa.directory;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 配置中的旧路径只用来确定默认根节点。后续勾选和父子归属均以 OA ID 为准。 */
public final class OaOrganizationTree {
  public record Department(String id, String parentId, String name, String path) {}
  private final Map<String, Department> departments = new LinkedHashMap<>();
  private final Map<String, String> defaults = new LinkedHashMap<>();
  private final List<String> missing = new ArrayList<>();
  private final int organizationCount;

  OaOrganizationTree(List<JsonNode> rows, List<String> configured) {
    organizationCount = rows.size();
    Map<String, JsonNode> raw = new LinkedHashMap<>();
    for (var row : rows) {
      String id = field(row, "id");
      if (id.isEmpty() || raw.putIfAbsent(id, row) != null)
        throw new OaPersonDirectoryException("OA 组织 ID 为空或重复，请核对组织架构");
    }
    for (var entry : raw.entrySet()) {
      String id = entry.getKey();
      var row = entry.getValue();
      var seen = new HashSet<String>();
      var parts = new ArrayList<String>();
      String node = id;
      while (raw.containsKey(node)) {
        if (!seen.add(node)) throw new OaPersonDirectoryException("OA 组织层级存在循环");
        JsonNode parent = raw.get(node);
        if (!parent.path("status").asBoolean(true) || parent.path("is_delete").asBoolean(false)) {
          parts.clear();
          break;
        }
        String name = field(parent, "name");
        if (name.isEmpty()) throw new OaPersonDirectoryException("OA 组织名称为空");
        parts.addFirst(name);
        node = field(parent, "parent");
      }
      if (!parts.isEmpty())
        departments.put(id, new Department(id, field(row, "parent"), field(row, "name"), String.join("/", parts)));
    }
    if (departments.isEmpty()) throw new OaPersonDirectoryException("未获取到有效的 OA 组织架构");
    for (String path : configured) {
      var matches = departments.values().stream()
          .filter(dept -> dept.path().equals(path) || dept.path().endsWith("/" + path)).toList();
      if (matches.size() == 1) defaults.put(matches.getFirst().id(), path);
      else missing.add(path);
    }
  }

  public List<Department> departments() { return List.copyOf(departments.values()); }
  public List<String> defaultIds() { return List.copyOf(defaults.keySet()); }
  public List<String> missingDefaults() { return List.copyOf(missing); }
  int organizationCount() { return organizationCount; }
  Department department(String id) { return departments.get(id); }

  Department require(String id) {
    Department department = departments.get(id);
    if (department == null)
      throw new OaPersonDirectoryException("OA 部门已停用或不存在，请刷新组织架构后核对");
    return department;
  }

  // 同一部门勾选多次，或同时勾选了它的上级，只追加最高一级。
  List<String> newRoots(List<String> requested, List<String> saved) {
    Set<String> candidates = new LinkedHashSet<>(requested);
    Set<String> existing = new HashSet<>(saved);
    existing.addAll(defaults.keySet());
    var roots = new ArrayList<String>();
    for (String id : candidates) {
      var dept = require(id);
      if (existing.contains(id)) continue;
      var parent = departments.get(dept.parentId());
      while (parent != null && !existing.contains(parent.id()) && !candidates.contains(parent.id()))
        parent = departments.get(parent.parentId());
      if (parent == null) roots.add(id);
    }
    return List.copyOf(roots);
  }

  Map<String, String> targets(List<String> extra, boolean includeDefaults) {
    var ids = new LinkedHashMap<String, String>();
    if (includeDefaults) ids.putAll(defaults);
    for (String id : extra) ids.putIfAbsent(id, require(id).path());
    if (ids.isEmpty()) throw new OaPersonDirectoryException("目标大部门在 OA 组织树中均未找到");
    return ids;
  }

  private static String field(JsonNode node, String key) {
    return node.path(key).asText("").trim();
  }
}
