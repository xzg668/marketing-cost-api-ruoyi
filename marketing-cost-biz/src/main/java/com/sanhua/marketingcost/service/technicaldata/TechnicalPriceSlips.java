package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataPriceApplicationService.Scope;
import com.sanhua.marketingcost.service.technicaldata.TechnicalPriceSlipStore.Document;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 价格批单属于补录产品。上传不建立价格草稿，也不改变分派、送审或取价结果。 */
@Service
@RequiredArgsConstructor
public class TechnicalPriceSlips {
  private final TechnicalDataPriceApplicationService prices;
  private final TechnicalDataOaRecipientRepository recipients;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataReadPolicy readPolicy;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalPriceSlipStore store;

  public record Listing(boolean editable, List<Document> files) {}

  @Transactional(readOnly = true)
  public Listing list(Long productId, Long versionId, TechnicalDataActor actor) {
    var scope = prices.scope(productId, actor, null);
    if (versionId == null && uploadOwner(scope, actor) != null)
      return new Listing(true, store.list(productId, Integer.MAX_VALUE, null));
    return new Listing(false, submittedFiles(scope, versionId, actor));
  }

  @Transactional
  public Document upload(Long productId, Integer expectedVersion, String fileName, byte[] bytes, TechnicalDataActor actor) {
    if (expectedVersion == null || expectedVersion < 0) throw new IllegalArgumentException("请刷新产品资料后再上传价格批单");
    var scope = prices.scope(productId, actor, expectedVersion);
    Long owner = uploadOwner(scope, actor);
    if (owner == null) throw forbidden();
    // 每次送审会在同一产品锁下新建递增版本。退回后追加的批单不能出现在旧提交中。
    return store.append(productId, fileName, bytes, actor.userId(), owner, repository.maxVersionNo(productId) + 1);
  }

  @Transactional(readOnly = true)
  public TechnicalDataAttachmentStore.StoredFile download(Long productId, Long versionId, String sha256, TechnicalDataActor actor) {
    var document = list(productId, versionId, actor).files().stream()
        .filter(file -> file.sha256().equals(sha256)).findFirst().orElseThrow(TechnicalPriceSlips::forbidden);
    return store.read(productId, document);
  }

  /** 管理员代传时记录实际办理人，批单随办理人的提交归档。 */
  private Long uploadOwner(Scope scope, TechnicalDataActor actor) {
    if (!scope.activeProduct()) return null;
    var price = scope.module();
    var task = scope.task();
    if (Integer.valueOf(1).equals(price.getRequiredFlag())) {
      if (!actor.canEditModule(task, price)) return null;
      return price.getAssigneeUserId() == null ? actor.userId() : price.getAssigneeUserId();
    }

    // 价格齐全时只开放批单，限整款在办人员。多人分工时不能借其他模块的权限维护价格附件。
    if (!"NOT_REQUIRED".equals(price.getModuleStatus()) || Integer.valueOf(0).equals(price.getOaEditAllowed())
        || !actor.canEdit() || scope.modules().stream().noneMatch(row -> actor.canEditModule(task, row))) return null;
    if (actor.canFillUnassigned(task)) return actor.userId();
    if (task.getOaAssignmentVersion() == null || task.getOaAssignmentVersion() == 0)
      return Objects.equals(task.getAssigneeUserId(), actor.userId()) ? actor.userId() : null;
    var people = recipients.current(task.getId());
    if (people.size() != 1) return null;
    var owner = people.getFirst();
    if (!"CONFIRMED".equals(owner.dispatchStatus()) || !"OPEN".equals(owner.todoStatus())
        || owner.userId() != actor.userId() && !actor.admin()
        || price.getAssigneeUserId() != null && price.getAssigneeUserId() != owner.userId()) return null;
    return owner.userId();
  }

  private List<Document> submittedFiles(Scope scope, Long requested, TechnicalDataActor actor) {
    var product = scope.product();
    Long id = requested;
    if (id == null && Integer.valueOf(1).equals(scope.module().getRequiredFlag()))
      id = readPolicy.version(product, scope.module(), actor, null);
    if (id == null) id = product.getLatestSubmittedVersionId();
    if (id == null) return List.of();
    var version = repository.findVersion(id).orElseThrow(TechnicalPriceSlips::forbidden);
    if (!product.getId().equals(version.getProductId())) throw forbidden();
    if (!Set.of("SUBMITTED", "APPROVED", "RETURNED").contains(version.getVersionStatus())) return List.of();

    // 退回后查价可能新增或移除 PRICE。历史范围取冻结版本，不能用今天的分派判断。
    boolean includesPrice = codec.readReferenceSnapshot(version.getReferenceSnapshotJson()).stream()
        .anyMatch(row -> row.required() && "PRICE".equals(row.moduleType()));
    if (includesPrice) {
      if (requested != null) readPolicy.version(product, scope.module(), actor, requested);
      return store.list(product.getId(), version.getVersionNo(), null);
    }
    // 非价格分工的提交只能携带本办理人的批单，不能带出其他人还没提交的草稿。
    var submitter = version.getCreatedBy();
    if (submitter == null || !actor.canViewSubmittedTask(scope.task()) && !submitter.equals(actor.userId()))
      return List.of();
    return store.list(product.getId(), version.getVersionNo(), submitter);
  }

  private static TechnicalDataTaskException forbidden() {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "当前无权操作此价格批单");
  }
}
