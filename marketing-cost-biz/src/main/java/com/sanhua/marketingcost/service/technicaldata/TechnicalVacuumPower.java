package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSharedModuleInfo;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSolderSaveRequest;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumEntry;
import java.util.List;
import java.util.Objects;

/** 真空炉与辅料共用一个办理入口，分别判断是否需要填。满炉数按完整型号复用，不能用料号替代。 */
public final class TechnicalVacuumPower {
  static final String CMS_INCLUDED = "CMS_AUXILIARY_WITH_POWER";
  static final String ONLY = "PLATE_VACUUM_ONLY";
  static final String AUX_BOTH = "PLATE_VACUUM_AND_AUXILIARY";
  static final String AUX_RETAINED = "PLATE_VACUUM_KEEP_AUXILIARY";
  // 旧版已经分派或冻结的焊料仍按原模块读取，新增待办只在辅料下办理。
  static final String BOTH = "PLATE_VACUUM_AND_SOLDER";
  static final String RETAINED = "PLATE_VACUUM_KEEP_SOLDER";
  private TechnicalVacuumPower() {}

  public static boolean coveredByCms(List<TechnicalDataModuleRequirement> checks) {
    return checks.stream().anyMatch(row -> CMS_INCLUDED.equals(row.reasonCode()));
  }

  static boolean cmsReference(com.sanhua.marketingcost.entity.QuoteTechModule module) {
    return "AUXILIARY".equals(module.getModuleType()) && CMS_INCLUDED.equals(module.getRequirementReasonCode())
        && CMS_INCLUDED.equals(module.getReferenceSourceType());
  }

  public static boolean requested(String reason) {
    return onlyPower(reason) || AUX_BOTH.equals(reason) || BOTH.equals(reason);
  }

  public static boolean onlyPower(String reason) {
    return ONLY.equals(reason) || AUX_RETAINED.equals(reason) || RETAINED.equals(reason);
  }

  record Check(List<TechnicalDataModuleRequirement> requirements, List<TechnicalDataSharedModuleInfo> shared) {}

  /** 只有本次命中的 CMS 电费可以替代用电资料，其他辅料、跨单技术补录仍按本型号查缺。 */
  static Check check(QuoteBomReadContext context, PlateVacuumCatalog catalog,
      List<TechnicalDataModuleRequirement> original, List<TechnicalDataSharedModuleInfo> shared,
      java.util.function.BooleanSupplier submittedAuxiliary) {
    var requirements = TechnicalDataSharedModuleQuery.applySharedSources(original, shared);
    var prior = new Check(requirements, shared);
    if (!PlateVacuumPower.applies(context.materialOrganizationCode())) return prior;
    var auxiliary = requirements.stream().filter(r -> "AUXILIARY".equals(r.moduleType())).findFirst().orElse(null);
    if (auxiliary == null || CMS_INCLUDED.equals(auxiliary.reasonCode())
        || "SOURCE_NOT_CHECKED".equals(auxiliary.reasonCode())
        || auxiliary.availability() == TechnicalDataAvailability.ERROR) return prior;
    String model = Objects.toString(context.productModel(), "").strip();
    TechnicalDataModuleRequirement next;
    if (model.isBlank()) {
      next = error(auxiliary, "PLATE_VACUUM_MODEL_MISSING", "报价需求单未填写产品型号，无法查询板换真空炉用电");
    } else {
      try {
        if (catalog.find(model) != null) return prior;
        next = auxiliary.required() && submittedAuxiliary.getAsBoolean()
            ? retained(model, auxiliary.checkedAt()) : missing(auxiliary.required(), model, auxiliary.checkedAt());
      } catch (org.springframework.dao.DataAccessException failure) {
        next = error(auxiliary, "PLATE_VACUUM_QUERY_FAILED", "板换真空炉用电费用一览表读取失败，请核实后重试");
      }
    }
    var replacement = next;
    return new Check(requirements.stream().map(row -> row == auxiliary ? replacement : row).toList(),
        shared.stream().filter(row -> !"AUXILIARY".equals(row.moduleType())).toList());
  }

  private static TechnicalDataModuleRequirement error(TechnicalDataModuleRequirement row, String code, String reason) {
    return new TechnicalDataModuleRequirement("AUXILIARY", false, code, reason, TechnicalDataAvailability.ERROR,
        row.sourceReference(), row.checkedAt());
  }

  static TechnicalDataModuleRequirement missing(boolean auxiliary, String model, java.time.LocalDateTime checkedAt) {
    return new TechnicalDataModuleRequirement("AUXILIARY", true, auxiliary ? AUX_BOTH : ONLY,
        (auxiliary ? "请核实辅料，并" : "请") + "确认型号 " + model + " 是否需要真空炉用电，需要时填写满炉摆放总数量 N",
        TechnicalDataAvailability.MISSING, "VACUUM:" + model, checkedAt);
  }

  static TechnicalDataModuleRequirement retained(String model, java.time.LocalDateTime checkedAt) {
    var power = missing(false, model, checkedAt);
    return new TechnicalDataModuleRequirement("AUXILIARY", true, AUX_RETAINED, "沿用原提交辅料，" + power.reason(),
        power.availability(), power.sourceReference(), checkedAt);
  }

  static PlateVacuumEntry input(String reason, String model, TechnicalDataSolderSaveRequest request) {
    boolean only = onlyPower(reason);
    if (only != ONLY.equals(request.getEntryMode())) {
      throw invalid(only ? "焊料已有依据，本次只需确认真空炉用电" : "请先确认焊料资料");
    }
    return decision(reason, model, request.getVacuumChoice(), request.getVacuumQuantity());
  }

  static PlateVacuumEntry decision(String reason, String model, String choice, java.math.BigDecimal quantity) {
    if (!requested(reason)) {
      if (choice != null || quantity != null) throw invalid("当前型号无需补录真空炉用电");
      return null;
    }
    if (!"YES".equals(choice) && !"NO".equals(choice)) throw invalid("请选择是否需要真空炉用电");
    if ("NO".equals(choice) && quantity != null) throw invalid("无需真空炉用电时不能填写满炉数");
    try {
      return new PlateVacuumEntry(null, model, "YES".equals(choice), quantity == null ? null : quantity.intValueExact());
    } catch (ArithmeticException ex) {
      throw invalid("满炉摆放总数量 N 必须为正整数，且不超过 2147483647");
    } catch (IllegalArgumentException ex) {
      throw invalid(ex.getMessage());
    }
  }

  static boolean unchanged(TechnicalDataSolderSaveRequest input, PlateVacuumEntry saved) {
    if (saved == null) return input.getVacuumChoice() == null && input.getVacuumQuantity() == null;
    if (!saved.required()) return "NO".equals(input.getVacuumChoice()) && input.getVacuumQuantity() == null;
    return "YES".equals(input.getVacuumChoice()) && input.getVacuumQuantity() != null
        && input.getVacuumQuantity().compareTo(java.math.BigDecimal.valueOf(saved.quantity())) == 0;
  }

  private static TechnicalDataTaskException invalid(String message) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST, message);
  }
}
