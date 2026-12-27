package com.sanhua.marketingcost.service.technicaldata;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceReference;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceParameters;
import com.sanhua.marketingcost.entity.PriceLinkedItem;
import com.sanhua.marketingcost.entity.PriceVariableBinding;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.PriceLinkedItemMapper;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
public class TechnicalDataPriceReferences {
  private final PriceLinkedItemMapper rows;
  private final OaMessageCodec json;
  private final com.sanhua.marketingcost.mapper.PriceVariableBindingMapper bindings;
  public TechnicalDataPriceReferences(PriceLinkedItemMapper rows, OaMessageCodec json,
      com.sanhua.marketingcost.mapper.PriceVariableBindingMapper bindings) {
    this.rows = rows; this.json = json; this.bindings = bindings;
  }

  public List<TechnicalDataPriceReference> search(QuoteTechTask task, String searchBy, String keyword) {
    if (keyword == null || keyword.isBlank() || keyword.length() > 100) throw new IllegalArgumentException("请输入料号或型号");
    if (!List.of("CODE", "MODEL").contains(searchBy)) throw new IllegalArgumentException("不支持的查询方式");
    var query = Wrappers.lambdaQuery(PriceLinkedItem.class)
        .notIn(PriceLinkedItem::getRuleStatus, "STAGED", "NOT_SELECTED", PriceLinkedItem.VOIDED)
        .eq(PriceLinkedItem::getBusinessUnitType, task.getBusinessUnitType());
    if ("CODE".equals(searchBy)) query.eq(PriceLinkedItem::getMaterialCode, keyword.trim());
    else query.like(PriceLinkedItem::getSpecModel, keyword.trim());
    var matches = rows.selectList(query.orderByDesc(PriceLinkedItem::getPricingMonth)
        .orderByDesc(PriceLinkedItem::getId).last("LIMIT 50"));
    if (matches.isEmpty()) return List.of();
    var current = bindings.selectList(Wrappers.lambdaQuery(PriceVariableBinding.class)
        .in(PriceVariableBinding::getLinkedItemId, matches.stream().map(PriceLinkedItem::getId).toList())
        .isNull(PriceVariableBinding::getExpiryDate)).stream()
        .collect(Collectors.groupingBy(PriceVariableBinding::getLinkedItemId));
    return matches.stream().map(row -> snapshot(row, current.getOrDefault(row.getId(), List.of()))).toList();
  }

  public TechnicalDataPriceReference require(QuoteTechTask task, Long id, String fingerprint) {
    var value = current(task, id);
    if (!Objects.equals(value.fingerprint(), fingerprint)) throw changed();
    return value;
  }

  void verifySaved(QuoteTechTask task, TechnicalDataPriceReference saved) {
    var value = current(task, saved.id());
    if (!Objects.equals(saved.formula(), value.formula()) || !Objects.equals(saved.bindings(), value.bindings())
        || !Objects.equals(saved.materialNo(), value.materialNo()) || !Objects.equals(saved.unit(), value.unit())
        || !Objects.equals(saved.organizationCode(), value.organizationCode())
        || !Objects.equals(saved.businessUnit(), value.businessUnit())
        || !Objects.equals(saved.taxIncluded(), value.taxIncluded())) throw changed();
  }

  private TechnicalDataPriceReference current(QuoteTechTask task, Long id) {
    var row = id == null ? null : rows.selectById(id);
    if (row == null || !Objects.equals(row.getBusinessUnitType(), task.getBusinessUnitType())) throw new IllegalArgumentException("参考公式不存在或不属于当前业务单元");
    if (PriceLinkedItem.VOIDED.equals(row.getRuleStatus()))
      throw new IllegalArgumentException("该参考公式已作废，请重新查询");
    if ("STAGED".equals(row.getRuleStatus()) || "NOT_SELECTED".equals(row.getRuleStatus()))
      throw new IllegalArgumentException("该参考公式尚未生效");
    return snapshot(row, bindings.findCurrentByLinkedItemId(row.getId()));
  }

  private TechnicalDataTaskException changed() {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT,
        "参考公式已变化，请重新查询；本次输入仍保留");
  }

  private TechnicalDataPriceReference snapshot(PriceLinkedItem row, List<PriceVariableBinding> active) {
    // 旧价格行没有重量、费用单位列，不能默认为克；使用者须明确本次参数单位。
    var params = new PriceParameters(row.getBlankWeight(), row.getNetWeight(), null, row.getProcessFee(), row.getAgentFee(), null);
    var copiedBindings = active.stream()
        .sorted(java.util.Comparator.comparing(PriceVariableBinding::getTokenName))
        .map(binding -> new TechnicalDataPriceReference.Binding(binding.getTokenName(), binding.getFactorCode(),
            binding.getPriceSource(), binding.getFactorIdentityId(), binding.getBuScoped())).toList();
    if (copiedBindings.stream().map(TechnicalDataPriceReference.Binding::tokenName).distinct().count() != copiedBindings.size()) {
      throw new IllegalArgumentException("参考公式存在重复影响因素绑定，请先核实原公式");
    }
    var value = new TechnicalDataPriceReference(row.getId(), row.getMaterialCode(), row.getMaterialName(), row.getSpecModel(),
        row.getUnit(), row.getOrgCode(), row.getBusinessUnitType(), row.getPricingMonth(), row.getFormulaExpr(), row.getFormulaExprCn(),
        params, row.getTaxIncluded(), row.getSupplierName(), row.getSourceInputSnapshotJson(), null, copiedBindings);
    return new TechnicalDataPriceReference(value.id(), value.materialNo(), value.name(), value.model(), value.unit(), value.organizationCode(),
        value.businessUnit(), value.month(), value.formula(), value.formulaText(), value.parameters(), value.taxIncluded(),
        value.supplierName(), value.inputSnapshotJson(), json.canonicalHash(value), copiedBindings);
  }
}
