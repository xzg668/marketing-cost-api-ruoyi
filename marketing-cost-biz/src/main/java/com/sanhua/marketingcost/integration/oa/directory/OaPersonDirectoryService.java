package com.sanhua.marketingcost.integration.oa.directory;

import com.sanhua.marketingcost.integration.oa.OaInterfaceLog;
import java.util.List;
import java.util.function.BiConsumer;
import org.springframework.stereotype.Service;

@Service
public class OaPersonDirectoryService {
  public record ScopeView(boolean available, String message, List<String> configured,
      List<OaOrganizationTree.Department> departments, List<String> defaultIds,
      List<String> missingDefaults, List<OaPersonScopeRepository.Saved> additions) {}

  private final OaPersonDirectoryGateway gateway;
  private final OaPersonDirectoryRepository repository;
  private final OaPersonScopeRepository scope;
  private final OaPersonDirectoryProperties properties;

  public OaPersonDirectoryService(OaPersonDirectoryGateway gateway, OaPersonDirectoryRepository repository,
      OaPersonScopeRepository scope, OaPersonDirectoryProperties properties) {
    this.gateway = gateway;
    this.repository = repository;
    this.scope = scope;
    this.properties = properties;
  }

  public ScopeView view() {
    var saved = scope.saved();
    String message = "当前环境未启用 OA 人员同步";
    if (properties.isEnabled()) {
      try {
        var tree = gateway.organizations();
        return new ScopeView(true, "", properties.getTargetDepartments(), tree.departments(),
            tree.defaultIds(), tree.missingDefaults(), saved);
      } catch (RuntimeException unavailable) {
        message = "暂时无法读取 OA 组织架构，请稍后刷新。已保存的同步范围不变。";
      }
    }
    return new ScopeView(false, message, properties.getTargetDepartments(), List.of(),
        List.of(), List.of(), saved);
  }

  /** 启动与日常同步均以原配置加已保存的增选范围为准。 */
  public OaPersonDirectoryRepository.SyncResult synchronize() {
    return sync(List.of(), true, (done, total) -> {});
  }

  public OaPersonDirectoryRepository.SyncResult add(List<String> ids, BiConsumer<Integer, Integer> progress) {
    return sync(ids, false, progress);
  }

  private OaPersonDirectoryRepository.SyncResult sync(List<String> ids, boolean full,
      BiConsumer<Integer, Integer> progress) {
    try (var call = OaInterfaceLog.start("OA_DIRECTORY_SYNC")) {
      try {
        var saved = scope.saved();
        var savedIds = saved.stream().map(OaPersonScopeRepository.Saved::id).toList();
        var tree = gateway.organizations();
        var roots = full ? savedIds : tree.newRoots(ids, savedIds);
        if (!full && roots.isEmpty()) throw new AlreadyIncluded();
        // 网络读取在事务外完成，取齐所有页和人员明细后才允许写入。
        var snapshot = gateway.load(tree, roots, full, progress);
        var result = full ? scope.replace(saved, snapshot)
            : scope.append(saved, roots.stream().map(tree::require).toList(), snapshot);
        call.field("batchId", result.batchId()).field("total", result.totalPeople())
            .field("selectable", result.selectablePeople()).field("full", full);
        call.success();
        return result;
      } catch (RuntimeException exception) {
        call.failure(exception);
        throw exception;
      }
    }
  }

  static final class AlreadyIncluded extends OaPersonDirectoryException {
    AlreadyIncluded() { super("所选部门已在同步范围内，请刷新后查看"); }
  }

  public List<OaPersonDirectoryOption> search(String keyword, int limit, int offset) {
    return repository.search(keyword, limit, offset);
  }
}
