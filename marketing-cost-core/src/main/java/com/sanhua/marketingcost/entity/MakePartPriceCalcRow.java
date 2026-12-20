package com.sanhua.marketingcost.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

/**
 * 制造件价格生成明细。
 *
 * <p>一行代表同一生成批次内 parent_material_no + child_material_no + scrap_code 的一条核算明细。
 * 重量字段统一为 g；后续计算遇到元/kg 单价时必须先除以 1000。
 */
@Getter
@Setter
@TableName("lp_make_part_price_calc_row")
public class MakePartPriceCalcRow {

  @TableField(exist = false)
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  private String displayReason;

  @TableId(type = IdType.AUTO)
  private Long id;

  private String calcBatchId;
  private Long sourceCostingRowId;
  private Long rawSourcePriceRecordId;
  private String rawSourcePriceBatchNo;
  private String rawInputSnapshotJson;
  private Long scrapSourcePriceRecordId;
  private String scrapSourcePriceBatchNo;
  private String scrapInputSnapshotJson;
  private String oaNo;

  @TableField(fill = FieldFill.INSERT)
  private String businessUnitType;

  private String pricingMonth;
  private LocalDateTime priceAsOfTime;
  private String priceScenarioType;
  private String parentMaterialNo;
  private String parentMaterialName;
  private String drawingNo;
  private String itemProcessType;
  private String childMaterialNo;
  private String childMaterialName;
  private String childMaterialSpec;
  private String stockUnit;
  private BigDecimal qtyPerParent;
  private BigDecimal grossWeightG;
  private BigDecimal netWeightG;
  /** 与实际采用的净重一起进入成本快照，历史不再查询当前更正。 */
  @TableField(exist = false)
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  private BigDecimal originalNetWeightG;
  /** Actual U9 recovered byproduct weight; saved in calculation evidence, not a new DB column. */
  @TableField(exist = false)
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  private BigDecimal recoveredScrapWeightG;
  private String rawPriceType;
  private BigDecimal rawUnitPrice;
  private String scrapCode;
  private String scrapName;
  private String scrapPriceType;
  private BigDecimal scrapUnitPrice;
  private Boolean noScrapConfirmed;
  private Long noScrapConfirmationId;
  private BigDecimal outsourceFee;
  private BigDecimal costPrice;
  private BigDecimal parentTotalCostPrice;
  private Boolean priceComplete;
  private String status;
  private String remark;

  @TableField(fill = FieldFill.INSERT)
  private LocalDateTime createdAt;
}
