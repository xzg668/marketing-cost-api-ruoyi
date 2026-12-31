package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.LocalDateTime;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumModelsChanged;
import java.util.Collections;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** I03 仅冻结技术意见。OA 通知本轮回到核算员后，才将型号和满炉数作为公共资料。 */
@Service
@RequiredArgsConstructor
public class TechnicalVacuumPublication {
  private final JdbcTemplate jdbc;
  private final TechnicalModuleAcceptance acceptance;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataParticipantVersions versions;
  private final TechnicalDataVersionContentCodec codec;
  private final PlateVacuumCatalog catalog;
  private final PlateVacuumPower.CmsCoverage cmsCoverage;
  private final TechnicalDataPendingState pending;
  private final QuoteTechModuleMapper modules;

  /** 旧任务只在 OA 确认退回本人辅料板块后追加问题，已提交版本不动。 */
  void returned(QuoteTechTask task, QuoteTechProduct product) {
    if (!PlateVacuumPower.applies(task.getApplicableOrgCode())) return;
    var row = repository.lockModules(product.getId()).stream()
        .filter(m -> "AUXILIARY".equals(m.getModuleType()) && "RETURNED".equals(m.getModuleStatus()))
        .findFirst().orElseThrow();
    // 公共用电依据由办理人打开原待办时复核，包括更换来源后同时缺少辅料的情况。
    if (TechnicalVacuumPower.cmsReference(row)) return;
    addToOpenModule(row, product);
  }

  /** 调用人已锁定板换任务并确认该辅料板块仍由本人办理。 */
  boolean addToOpenModule(QuoteTechModule row, QuoteTechProduct product) {
    return addToOpenModule(row, product, null);
  }

  boolean addToOpenModule(QuoteTechModule row, QuoteTechProduct product, TechnicalDataSourceFact selected) {
    if (!"AUXILIARY".equals(row.getModuleType()) || TechnicalVacuumPower.requested(row.getRequirementReasonCode())) return false;
    String model = product.getSourceModel();
    if (model == null || model.isBlank() || catalog.find(model) != null
        || (selected == null ? cmsCoverage.usesCmsElectricity(product.getOaFormItemId(), product.getAccountingMonth())
            : TechnicalVacuumPower.CMS_INCLUDED.equals(selected.reasonCode()))) return false;
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var returned = "RETURNED".equals(row.getModuleStatus());
    boolean retain = returned && !TechnicalBomModuleCoverage.covered(row)
        && row.getCurrentVersionId() != null && !repository.findAuxItems(row.getCurrentVersionId()).isEmpty();
    var requirement = retain ? TechnicalVacuumPower.retained(model, now)
        : TechnicalVacuumPower.missing(!returned && !TechnicalBomModuleCoverage.covered(row) && !TechnicalVacuumPower.cmsReference(row), model, now);
    String status = returned ? "RETURNED" : row.getCurrentVersionId() == null ? "PENDING" : "EDITING";
    if (modules.refreshRequirement(row.getId(), row.getRowVersion(), requirement, status) != 1)
      throw new IllegalStateException("原辅料已变化，请刷新后核实用电");
    return true;
  }

  private record Submission(long task, long product, long module, long version, String model, String type) {}

  @Transactional(propagation = Propagation.MANDATORY)
  public void approved(long formId) {
    var rows = jdbc.query("""
        SELECT t.id, p.id, m.id, m.current_version_id, TRIM(i.sunl_model), m.module_type
        FROM lp_quote_tech_task t
        JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
        JOIN oa_form_item i ON i.id=p.oa_form_item_id AND i.oa_form_id=t.oa_form_id AND i.deleted=0
        JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.module_type IN ('AUXILIARY','SOLDER') AND m.required_flag=1
        WHERE t.oa_form_id=? AND t.active_flag=1 AND t.oa_flow_id IS NOT NULL
          AND m.requirement_reason_code IN (?,?,?,?,?) AND m.module_status IN ('SUBMITTED','APPROVED')
          AND m.current_version_id IS NOT NULL AND p.effective_version_id IS NOT NULL
        ORDER BY i.sunl_model, i.id
        """, (r, index) -> new Submission(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getString(5), r.getString(6)),
        formId, TechnicalVacuumPower.ONLY, TechnicalVacuumPower.BOTH, TechnicalVacuumPower.RETAINED,
        TechnicalVacuumPower.AUX_BOTH, TechnicalVacuumPower.AUX_RETAINED);
    for (var row : rows) {
      var task = repository.findTask(row.task()).orElseThrow();
      if (!acceptance.accepted(task, row.module(), row.version())) continue;
      var version = versions.verified(row.version(), row.product());
      var power = "AUXILIARY".equals(row.type()) ? codec.frozenVacuum(version) : codec.solder(version).vacuum();
      if (power == null || !power.model().equals(row.model()))
        throw new IllegalStateException("真空炉用电补录与本轮报价型号不一致，请核对技术提交版本");
      if (power.id() != null) continue; // 已引用一览表的原始行，不能用旧快照重新发布。
      catalog.approve(power.model(), power.required(), power.quantity(), row.version());
    }
  }

  /** 未分派清单按型号同步消项，包括没有料号的报价行。 */
  @EventListener
  public void refreshPending(PlateVacuumModelsChanged change) {
    if (change.models().isEmpty()) return;
    var items = jdbc.queryForList("""
        SELECT DISTINCT i.id FROM oa_form_item i
        JOIN lp_quote_costing_workspace w ON w.oa_form_item_id=i.id
        WHERE i.deleted=0 AND w.technical_check_json IS NOT NULL AND BINARY TRIM(i.sunl_model) IN (
        """ + String.join(",", Collections.nCopies(change.models().size(), "?")) + ")",
        Long.class, change.models().toArray());
    if (!items.isEmpty()) pending.changed(new TechnicalDataPendingState.Change(
        Set.of("AUXILIARY", "SOLDER"), null, Set.of(), Set.copyOf(items)));
  }
}
