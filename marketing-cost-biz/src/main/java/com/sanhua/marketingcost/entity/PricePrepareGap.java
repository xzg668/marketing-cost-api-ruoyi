package com.sanhua.marketingcost.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.sanhua.marketingcost.dto.priceprepare.NoScrapConfirmResponse;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

/** 价格准备缺口表，当前阶段只沉淀待补充事项，不触发 OA 推送。 */
@Getter
@Setter
@TableName("lp_price_prepare_gap")
public class PricePrepareGap {

  @TableId(type = IdType.AUTO)
  private Long id;

  private String prepareNo;
  private String periodMonth;
  private String actionType;
  private String actionTarget;
  private String oaNo;
  private Long oaFormItemId;
  private String topProductCode;
  private String materialCode;
  private String gapMaterialCode;
  /** 缺口料号品名快照，用于缺口处理页面展示。 */
  private String materialName;
  private String gapType;
  /** 结构化原因，例如 PRIMARY_SUPPLIER_PRICE_MISSING；gapType 仍保持协作大类。 */
  private String reasonCode;
  private String itemType;
  private String sourceTable;
  private String message;
  private String oaPushStatus;
  /** 1=当前最新缺口；0=历史缺口。 */
  private Integer currentFlag;

  @TableField(fill = FieldFill.INSERT)
  private String businessUnitType;

  @TableField(fill = FieldFill.INSERT)
  private LocalDateTime createdAt;

  @TableField(fill = FieldFill.INSERT_UPDATE)
  private LocalDateTime updatedAt;

  @TableField(exist = false)
  private String actionMaterialNo;

  /** 实际尝试的取价类型；历史缺口或无可用路由时为空。 */
  private String priceType;

  /** 本次工作台展示原因；不改变保存的缺口分类、取价或补录判定。 */
  @TableField(exist = false)
  private String displayReasonCode;

  @TableField(exist = false)
  private String displayGapType;

  @TableField(exist = false)
  private String displayMessage;

  @TableField(exist = false)
  private String displayAction;

  /** 第四步只读展示，取当次检查的料品组织和缺口子件。 */
  public record FinanceMaterial(String organization, String model, String specification, String material, String unit,
      String category, String reason) {}

  @TableField(exist = false)
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  private FinanceMaterial financeMaterial;

  @TableField(exist = false)
  private Boolean canConfirmNoScrap;

  @TableField(exist = false)
  private Long noScrapConfirmationId;

  @TableField(exist = false)
  private String noScrapConfirmationStatus;

  @TableField(exist = false)
  private NoScrapConfirmResponse noScrapConfirmation;

  @TableField(exist = false)
  private String confirmedBy;

  @TableField(exist = false)
  private LocalDateTime confirmedAt;

  @TableField(exist = false)
  private String confirmReason;
}
