package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomRepository;
import com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Reads the selected immutable occurrence; never substitutes another product's package snapshot. */
@Component
public class TechnicalBomPackageInputs {
  private final QuoteEffectiveBomRepository builds;
  private final MonthlyBomSnapshotDetailService details;
  private final com.sanhua.marketingcost.mapper.QuoteBomMonthlySnapshotMapper snapshots;
  public TechnicalBomPackageInputs(QuoteEffectiveBomRepository builds,MonthlyBomSnapshotDetailService details,
      com.sanhua.marketingcost.mapper.QuoteBomMonthlySnapshotMapper snapshots) {
    this.builds=builds;this.details=details;this.snapshots=snapshots;
  }
  public record Input(BomRawHierarchy parent,List<BomRawHierarchy> children) {}
  public Input read(BomCostingRow parent) {
    var nodes=builds.findNodesByBuildBatchId(parent.getBuildBatchId());
    var matches=nodes.stream().filter(n->TechnicalBomPreparationSource.isTechnical(n.getSourceBomType())
        && Objects.equals(n.getNodePath(),parent.getCurrentSourcePath())).toList();
    if(matches.isEmpty()) return null;
    if(matches.size()!=1) throw new IllegalArgumentException("包装冻结来源实例不唯一");
    var node=matches.getFirst();
    var snapshot=snapshots.selectById(node.getOriginMonthlySnapshotId());
    if(snapshot==null || !Objects.equals(snapshot.getSourceOaFormItemId(),parent.getOaFormItemId())
        || !Objects.equals(node.getCostPeriodMonth(),parent.getPeriodMonth())
        || !Objects.equals(node.getMaterialCode(),parent.getMaterialCode()))
      throw new IllegalArgumentException("包装冻结来源不属于本产品及月份");
    var rows=details.load(node.getOriginMonthlySnapshotId());
    var selected=rows.stream().filter(r->Objects.equals(r.getPath(),node.getSourceNodePath())
        && Objects.equals(r.getMaterialCode(),node.getMaterialCode())
        && Objects.equals(r.getBuildBatchId(),node.getSourceBomBatchId())).toList();
    if(selected.size()!=1) throw new IllegalArgumentException("包装冻结来源缺失或重复");
    var raw=selected.getFirst();
    var children=rows.stream().filter(r->Objects.equals(r.getLevel(),raw.getLevel()+1)
        && Objects.equals(r.getParentCode(),raw.getMaterialCode()) && r.getPath().startsWith(raw.getPath())).toList();
    return new Input(raw,children);
  }
}
