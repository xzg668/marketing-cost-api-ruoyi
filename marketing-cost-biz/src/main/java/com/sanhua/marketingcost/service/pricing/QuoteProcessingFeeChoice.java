package com.sanhua.marketingcost.service.pricing;

import com.sanhua.marketingcost.dto.quotecosting.QuotePriceTypeRecognitionRow;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.QuotePriceTypeRecognitionService;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.reprice.QuotationWrite;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 从有权核算的当前报价行确认来源，保存范围仍为事业部、取价组织、料号和委外加工费用途。 */
@Service
public class QuoteProcessingFeeChoice {
  public record Selection(@NotBlank String periodMonth, @NotBlank String bomBuildBatchId,
      @NotBlank String materialCode, @NotBlank String priceOrgCode,
      @NotNull @PositiveOrZero Long expectedVersion, @NotNull @Positive Long inquiryRuleId) {}

  private final JdbcTemplate jdbc;
  private final QuotePricingPeriod periods;
  private final OaWorkflowAccessPolicy workflow;
  private final QuotePriceTypeRecognitionService recognition;
  private final MaterialSpecialPriceConfiguration config;

  public QuoteProcessingFeeChoice(JdbcTemplate jdbc, QuotePricingPeriod periods, OaWorkflowAccessPolicy workflow,
      QuotePriceTypeRecognitionService recognition, MaterialSpecialPriceConfiguration config) {
    this.jdbc = jdbc;
    this.periods = periods;
    this.workflow = workflow;
    this.recognition = recognition;
    this.config = config;
  }

  @QuotationWrite
  @Transactional(rollbackFor = Exception.class)
  public void select(String oaNo, long itemId, Selection selection, String actor) {
    String unit = BusinessUnitContext.getCurrentBusinessUnitType();
    String month = periods.requireActiveMonth(selection.periodMonth(), unit);
    var form = jdbc.queryForList("""
        SELECT f.id FROM oa_form f JOIN oa_form_item i ON i.oa_form_id=f.id
        WHERE f.oa_no=? AND i.id=? AND f.deleted=0 AND i.deleted=0 AND f.business_unit_type=?
          AND COALESCE(NULLIF(TRIM(i.business_unit_type),''),f.business_unit_type)=?
        FOR UPDATE
        """, Long.class, oaNo, itemId, unit, unit).stream().findFirst()
        .orElseThrow(() -> new IllegalArgumentException("当前业务单元没有这条报价产品"));
    workflow.requireCosting(form);
    workflow.requireItemOpen(form, itemId);
    var current = recognition.getRecognitionWithProcessingFeeReview(oaNo, itemId, month);
    if (!selection.bomBuildBatchId().equals(current.getBomBuildBatchId()))
      throw new IllegalArgumentException("报价物料已变化，请刷新后重新选择");
    var fee = flatten(current.getRows())
        .filter(row -> Boolean.TRUE.equals(row.getOutsourceProcessingFee()) && row.getProcessingFeeReview() != null)
        .filter(row -> selection.materialCode().equals(row.getMaterialCode())
            && selection.priceOrgCode().equals(row.getPriceOrgCode()))
        .filter(row -> row.getProcessingFeeReview().options().stream().anyMatch(option ->
            MaterialSpecialPricePolicy.INQUIRY_FIXED.equals(option.type())
                && selection.inquiryRuleId().equals(option.inquiryRuleId())))
        .findFirst().orElseThrow(() -> new IllegalArgumentException("当前委外行的固定询价已变化或不可用，请刷新后重新选择"));
    if (selection.expectedVersion() != fee.getProcessingFeeReview().policyVersion())
      throw new IllegalArgumentException("加工费来源已变化，请刷新后重新选择");
    config.chooseFixedInquiry(fee.getMaterialCode(), fee.getMaterialName(), fee.getPriceOrgCode(),
        selection.expectedVersion(), actor);
  }

  private static Stream<QuotePriceTypeRecognitionRow> flatten(List<QuotePriceTypeRecognitionRow> rows) {
    return rows.stream().flatMap(row -> Stream.concat(Stream.of(row), flatten(row.getChildren())));
  }
}
