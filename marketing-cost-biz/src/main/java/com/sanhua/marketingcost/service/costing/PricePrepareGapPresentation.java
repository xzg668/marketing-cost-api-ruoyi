package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.entity.PricePrepareGap;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapIssue;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReview;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.service.pricing.monthly.ManufacturingPriceLinkage;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 上方核算提示与下方缺口明细使用同一展示口径，不执行取价、不改变业务缺口。 */
public final class PricePrepareGapPresentation {
  public static final String INQUIRY_RANGE_MISSING = "INQUIRY_RANGE_MISSING";
  private static final String FEE_CONFIRMATION_REQUIRED = "OUTSOURCE_FEE_CONFIRMATION_REQUIRED";
  private static final String FEE_CONFIRMATION_LABEL = "委外加工费待财务确认";
  private static final String LINKAGE_LABEL = "未采用联动价";
  private PricePrepareGapPresentation() {}

  public static void enrich(QuotePricePrepareWorkbenchResponse response) {
    if (response == null || response.getGaps() == null || response.getGaps().getRecords() == null) return;
    var reviews = response.getSupplierPriceReviews() == null ? List.<SupplierPriceReview>of() : response.getSupplierPriceReviews();
    for (var gap : response.getGaps().getRecords()) {
      String code = material(gap);
      var review = reviews.stream().filter(r -> r != null && r.scope() != null
          && Objects.equals(code, r.scope().materialCode())
          && Set.of("PENDING", "WAIT_IMPORT").contains(text(r.status()))).findFirst().orElse(null);
      boolean priceGap = Set.of("MISSING_PRICE", "PRICE_SOURCE_ERROR").contains(text(gap.getGapType()));
      if (OutsourceScrapIssue.appliesTo(gap)) {
        boolean mapping = "MISSING_SCRAP_MAPPING".equals(gap.getGapType());
        boolean conflict = OutsourceScrapIssue.Reason.OUTSOURCE_MAPPING_CONFLICT.name().equals(gap.getReasonCode());
        String type = !mapping ? "委外废料重量待核对" : conflict ? "回收废料映射不唯一" : "缺回收废料映射";
        String action = !mapping ? "核对委外件净重和采购材料的报价重量"
            : conflict ? "在「CMS 回收废料映射」核对适用的回收料号" : "在「CMS 回收废料映射」补充回收料号";
        view(gap, gap.getReasonCode(), type, gap.getMessage(), action);
      } else if (ManufacturingPriceLinkage.REQUIRED.equals(gap.getReasonCode())) {
        view(gap, ManufacturingPriceLinkage.REQUIRED, LINKAGE_LABEL, gap.getMessage(), "补录联动价格表");
      } else if (FEE_CONFIRMATION_REQUIRED.equals(gap.getReasonCode())) {
        view(gap, FEE_CONFIRMATION_REQUIRED, FEE_CONFIRMATION_LABEL, gap.getMessage(), "在「取价来源」确认加工费来源");
      } else if (review != null && SupplierPriceSelectionService.SRM_PURCHASE.equals(review.scope().priceType())) {
        view(gap, "SUPPLIER_RATIO_REVIEW_REQUIRED", "待补供货比率", review.message(),
            canChoose(response, review.scopeKey()) ? "选择供应商或导入供货比率" : "请财务补齐供货比率");
      } else if ((priceGap && review != null) || "SUPPLIER_RATIO_REVIEW_REQUIRED".equals(gap.getReasonCode())) {
        boolean absent = review == null || review.candidates() == null || review.candidates().stream().allMatch(c -> c.supplyRatio() == null);
        view(gap, "SUPPLIER_RATIO_REVIEW_REQUIRED", absent ? "缺少供货比率" : "供货比率不足",
            review != null && "WAIT_IMPORT".equals(review.status())
                ? "已有供应商报价，等待财务导入供货比率后取价"
                : "已有多个供应商报价，供货比率无法确定取价；请财务维护供货比率或确认取价方式",
            "维护供货比率或确认取价方式");
      } else if ("MISSING_PRICE".equals(gap.getGapType()) && text(gap.getMessage()).contains("未命中询价区间")) {
        view(gap, INQUIRY_RANGE_MISSING, "缺价格", gap.getMessage(), "核对该物料的询价档位");
      } else if ("MISSING_RAW_PRICE".equals(gap.getReasonCode())) {
        view(gap, "MISSING_RAW_PRICE", "原料价格待核对", priceMessage(gap, "材料" + code + "本次未取得可用价格，请核对各价格来源"), "核对原料价格来源");
      } else if ("MISSING_SCRAP_PRICE".equals(gap.getReasonCode())) {
        view(gap, "MISSING_SCRAP_PRICE", "废料价格待核对", priceMessage(gap, "废料" + code + "本次未取得可用价格，请核对各价格来源"), "核对废料价格来源");
      } else if ("MISSING_PRICE".equals(gap.getGapType()) && !"WAITING".equals(gap.getReasonCode())) {
        view(gap, text(gap.getReasonCode()), "价格待核对", priceMessage(gap, "材料" + code + "本次未取得可用价格，请核对各价格来源"), "核对价格来源");
      } else if ("PRICE_SOURCE_ERROR".equals(gap.getGapType())) {
        view(gap, text(gap.getReasonCode()), "取价异常", text(gap.getMessage()), "核对取价来源及异常原因");
      } else {
        view(gap, text(gap.getReasonCode()), "WAITING".equals(gap.getReasonCode()) ? "价格待就绪" : "计价资料待完善",
            text(gap.getMessage()), text(gap.getActionTarget()));
      }
    }
  }

  private static boolean canChoose(QuotePricePrepareWorkbenchResponse response, String key) {
    return response.getSupplierPriceReviewMaterials() != null && response.getSupplierPriceReviewMaterials().stream()
        .anyMatch(row -> row.quickRatios() != null && (key == null || key.equals(row.scopeKey())));
  }

  public static String summary(QuotePricePrepareWorkbenchResponse response, String fallback) {
    enrich(response);
    if (response == null || response.getGaps() == null || response.getGaps().getRecords() == null || response.getGaps().getRecords().isEmpty()) return fallback;
    Map<String, LinkedHashSet<String>> groups = new LinkedHashMap<>();
    var linkedNames = new LinkedHashMap<String, String>();
    var recoveryIssues = new LinkedHashSet<String>();
    for (var gap : response.getGaps().getRecords()) {
      if (OutsourceScrapIssue.appliesTo(gap)) {
        recoveryIssues.add(gap.getDisplayMessage());
        continue;
      }
      String code = material(gap);
      groups.computeIfAbsent(gap.getDisplayGapType(), ignored -> new LinkedHashSet<>()).add(code);
      if (LINKAGE_LABEL.equals(gap.getDisplayGapType()) && !text(gap.getMaterialName()).isBlank())
        linkedNames.putIfAbsent(code, gap.getMaterialName() + "（" + code + "）");
    }
    String message = groups.entrySet().stream().map(entry -> {
      boolean linkage = LINKAGE_LABEL.equals(entry.getKey());
      String materials = entry.getValue().stream().limit(8)
          .map(code -> linkage ? linkedNames.getOrDefault(code, code) : code).collect(Collectors.joining("、"))
          + (entry.getValue().size() > 8 ? "等" + entry.getValue().size() + "种物料" : "");
      return linkage ? materials + ManufacturingPriceLinkage.INSTRUCTION : entry.getKey() + "：" + materials;
    })
        .collect(Collectors.joining("；"));
    if (groups.containsKey("缺少供货比率") || groups.containsKey("供货比率不足")) message += "；供货比率请财务维护或确认取价方式";
    if (groups.containsKey("待补供货比率")) message += canChoose(response, null)
        ? "；请选择供应商或导入供货比率" : "；请财务补齐供货比率后重新核算";
    if (groups.containsKey(FEE_CONFIRMATION_LABEL)) message += "；请财务在「取价来源」完成确认后再核算";
    if (!recoveryIssues.isEmpty()) {
      return recoverySummary(recoveryIssues) + (message.isEmpty() ? "" : "；" + message);
    }
    return message;
  }

  public static String recoverySummary(java.util.Collection<String> issues) {
    String details = issues.stream().limit(3).collect(Collectors.joining("；"));
    if (issues.size() > 3) details += "等" + issues.size() + "项";
    return details + "，请在第 4 步「价格源维护」处理";
  }

  public static String blockingCode(QuotePricePrepareWorkbenchResponse response) {
    enrich(response);
    var gaps = response == null || response.getGaps() == null ? null : response.getGaps().getRecords();
    if (gaps == null || gaps.isEmpty()) return "PRICE_MISSING";
    if (gaps.stream().allMatch(OutsourceScrapIssue::appliesTo)) return "MATERIAL_SHAPE_INPUT_MISSING";
    if (gaps.stream().allMatch(gap -> FEE_CONFIRMATION_REQUIRED.equals(gap.getDisplayReasonCode())))
      return FEE_CONFIRMATION_REQUIRED;
    long ratios = gaps.stream().filter(g -> "SUPPLIER_RATIO_REVIEW_REQUIRED".equals(g.getDisplayReasonCode())).count();
    return ratios == gaps.size() ? "SUPPLIER_RATIO_REVIEW_REQUIRED"
        : ratios > 0 ? "PRICE_AND_SUPPLIER_RATIO_MISSING" : "PRICE_MISSING";
  }

  private static void view(PricePrepareGap gap, String reason, String type, String message, String action) {
    gap.setDisplayReasonCode(reason); gap.setDisplayGapType(type); gap.setDisplayMessage(message); gap.setDisplayAction(action);
  }
  private static String material(PricePrepareGap gap) { return !text(gap.getGapMaterialCode()).isBlank() ? gap.getGapMaterialCode() : !text(gap.getMaterialCode()).isBlank() ? gap.getMaterialCode() : "未标识物料"; }
  private static String priceMessage(PricePrepareGap gap, String fallback) {
    String message = text(gap.getMessage());
    if (message.contains("parent_material_no") || message.contains("child_material_no") || message.contains("gross_weight_g") || message.contains("技术补录办理来源")) return fallback;
    return Set.of("财务指定", "年用量", "币种", "税口径", "税价口径", "行情档位", "主供", "指定供应商",
        "未发布", "未生效", "规格不匹配", "数量未命中", "适用档位").stream().anyMatch(message::contains) ? message : fallback;
  }
  private static String text(String value) { return value == null ? "" : value; }
}
