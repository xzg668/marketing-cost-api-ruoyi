package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishRequest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 一次分派按产品逐行确定负责人。提交始终按本人办理范围处理。 */
record TechnicalDataDispatchPlan(Long defaultUser, Map<String, Long> modules, Map<Long, Long> products,
    Map<Long, Long> redispatchRecipients) {
  TechnicalDataDispatchPlan(Long defaultUser, Map<String, Long> modules, Map<Long, Long> products) {
    this(defaultUser, modules, products, Map.of());
  }

  static TechnicalDataDispatchPlan from(TechnicalDataTaskPublishRequest request, List<Long> itemIds) {
    var plan = assignment(request, itemIds);
    var previous = request.getRedispatchRecipients();
    if (previous == null || previous.isEmpty()) return plan;
    if (!plan.modules().isEmpty()) throw invalid("在办产品按整款交接，不能同时调整模块分工");
    if (!Set.copyOf(itemIds).containsAll(previous.keySet())
        || previous.values().stream().anyMatch(TechnicalDataDispatchPlan::invalidId)
        || new HashSet<>(previous.values()).size() != previous.size()) {
      throw invalid("请核对再次分派的产品和原待办");
    }
    return new TechnicalDataDispatchPlan(plan.defaultUser(), plan.modules(), plan.products(), Map.copyOf(previous));
  }

  private static TechnicalDataDispatchPlan assignment(TechnicalDataTaskPublishRequest request, List<Long> itemIds) {
    var users = request.getAssigneeUserIds();
    var owners = request.getProductAssignees();
    var modules = request.getModuleAssignees();
    if (users == null && owners == null) return individual(request.getAssigneeUserId(), modules);
    if (request.getAssigneeUserId() != null || modules != null && !modules.isEmpty()) {
      throw invalid("按产品分工不能同时指定默认补录人或模块分工");
    }
    if (users == null || users.isEmpty() || users.stream().anyMatch(TechnicalDataDispatchPlan::invalidId)
        || new HashSet<>(users).size() != users.size()) {
      throw invalid("请选择有效且不重复的技术员");
    }
    if (owners == null || !owners.keySet().equals(Set.copyOf(itemIds))) {
      throw invalid("请为每个勾选的产品指定一位负责人，不能多选或漏选产品");
    }
    if (!new HashSet<>(owners.values()).equals(Set.copyOf(users))) {
      throw invalid("请只分配给本次选择的技术员，且每位技术员至少负责一个产品");
    }
    return new TechnicalDataDispatchPlan(null, Map.of(), Map.copyOf(owners));
  }

  static TechnicalDataDispatchPlan individual(Long userId, Map<String, Long> modules) {
    if (invalidId(userId)) throw invalid("assigneeUserId必须大于0");
    if (modules != null && (!TechnicalDataModuleType.codes().containsAll(modules.keySet())
        || modules.values().stream().anyMatch(TechnicalDataDispatchPlan::invalidId))) {
      throw invalid("模块分工无效");
    }
    return new TechnicalDataDispatchPlan(userId, modules == null ? Map.of() : Map.copyOf(modules), Map.of());
  }

  long owner(long itemId) {
    Long user = products.isEmpty() ? defaultUser : products.get(itemId);
    if (invalidId(user)) throw invalid("产品分工已变化，请重新核对负责人");
    return user;
  }

  boolean byProduct() {
    return !products.isEmpty();
  }

  private static boolean invalidId(Long id) { return id == null || id <= 0; }

  private static TechnicalDataTaskException invalid(String message) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST, message);
  }
}
