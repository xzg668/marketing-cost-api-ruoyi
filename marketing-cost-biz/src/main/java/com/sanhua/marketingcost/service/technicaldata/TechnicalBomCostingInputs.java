package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import com.sanhua.marketingcost.entity.BomU9Source;
import com.sanhua.marketingcost.service.MakePartNoScrapConfirmationService;
import com.sanhua.marketingcost.service.MakePartScrapMappingService;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Component;

/** Adapts complete-BOM quantities/weights to the existing calculator, without creating gallery records. */
@Component
public class TechnicalBomCostingInputs {
  private final TechnicalDataVersionContentCodec codec;
  private final MakePartScrapMappingService scraps;
  private final MakePartNoScrapConfirmationService noScrap;
  private final TechnicalNetWeights netWeights;
  public TechnicalBomCostingInputs(TechnicalDataVersionContentCodec codec,MakePartScrapMappingService scraps,
      MakePartNoScrapConfirmationService noScrap, TechnicalNetWeights netWeights) {
    this.netWeights = netWeights;
    this.codec=codec; this.scraps=scraps; this.noScrap=noScrap;
  }
  public Map<String,TechnicalManufacturingInputs.Input> read(TechnicalDataCostingSources.Source source) {
    var bom=source==null?null:codec.technicalBom(source.version()); if(bom==null) return Map.of();
    return read(bom,source.version().getId());
  }

  public Map<String,TechnicalManufacturingInputs.Input> read(TechnicalBomContent bom,Long versionId) {
    var paths=paths(bom,versionId); var result=new LinkedHashMap<String,TechnicalManufacturingInputs.Input>();
    var published = netWeights.findAll(bom.scope().businessUnit(), bom.scope().priceOrgCode(),
        bom.nodes().stream().filter(n -> "制造件".equals(n.input().attribute()))
            .map(TechnicalBomContent.Node::resolvedMaterialCode).toList());
    for(var parent:bom.nodes()) {
      if (parent.rawMaterial() != null && parent.quantityPerTop().signum() > 0) {
        String path = paths.get(parent.input().hierarchy());
        // 同图库按位置补的用料。原料独立计价时带回收项，父件上卷时由制造件成本处理。
        result.put(path, new TechnicalManufacturingInputs.Input(versionId, path, parent.rawMaterial(), false, true)
            .withAdoptedWeight(published));
        continue;
      }
      if(!"制造件".equals(parent.input().attribute()) || parent.quantityPerTop().signum() == 0) continue;
      var children=children(bom,parent.input().hierarchy());
      if(children.size()!=1||!"采购件".equals(children.getFirst().input().attribute())) continue;
      var raw=children.getFirst(); String unit=TechnicalBomValidation.unit(raw.purchasingUnit());
      var change = published.get(parent.resolvedMaterialCode());
      if (!Set.of("g","kg").contains(Objects.toString(unit,"")) || change == null && parent.input().netWeight() == null) continue;
      BigDecimal net = change != null ? change.afterG()
          : TechnicalDataManufacturingUnits.sourceWeightG(parent.input().netWeight(), parent.input().netWeightUnit());
      BigDecimal gross=TechnicalBomValidation.convert(raw.quantityPerParent(),unit,"g");
      if(gross.compareTo(net)<0) throw new IllegalArgumentException("完整BOM制造件原料用量小于单件净重："+parent.resolvedMaterialCode());
      var mappings=scraps.listMappings(raw.resolvedMaterialCode(),bom.scope().businessUnit(),bom.scope().accountingMonth()).stream()
          .map(ManufacturingScrap::fromMapping).toList();
      var confirmation=mappings.isEmpty()?noScrap.findEffective(raw.resolvedMaterialCode(),bom.scope().accountingMonth(),bom.scope().businessUnit()):null;
      String state=mappings.size()==1?"MATCHED":mappings.size()>1?"AMBIGUOUS":confirmation!=null&&"ACTIVE".equals(confirmation.getStatus())?"NO_SCRAP_CONFIRMED":"MISSING";
      var choice = parent.scrapChoice();
      boolean selected = choice != null && raw.resolvedMaterialCode().equals(choice.rawMaterialNo())
          && (choice.noScrap() || "MISSING".equals(state) || mappings.size() == 1
              && choice.scrap().materialNo().equals(mappings.getFirst().materialNo()));
      if (selected) {
        mappings = choice.noScrap() ? List.of() : List.of(choice.scrap());
        state = choice.noScrap() ? "NO_SCRAP_CONFIRMED" : "MATCHED";
      }
      var evidence=new ManufacturingNodeEvidence(parent.input().name(),parent.input().model(),parent.input().quantity(),parent.input().netWeight(),parent.input().netWeightUnit(),
          raw.input().name(),raw.input().specification(),state,mappings,false,false,selected);
      var input=new RawMaterial("TECH_BOM:"+parent.input().hierarchy(),parent.input().hierarchy(),null,parent.resolvedMaterialCode(),raw.resolvedMaterialCode(),null,
          net.movePointLeft(3),raw.quantityPerParent(),raw.purchasingUnit(),"TECH_"+bom.entryMode()+":"+versionId,gross.movePointLeft(3),null,evidence.withNetWeightChange(change));
      String path=paths.get(parent.input().hierarchy()); result.put(path,new TechnicalManufacturingInputs.Input(versionId,path,input));
    }
    return Map.copyOf(result);
  }
  /** Null means this is not a complete technical BOM; an empty list is an actual leaf. */
  public List<BomU9Source> children(TechnicalDataCostingSources.Source source,String parentPath) {
    var bom=source==null?null:codec.technicalBom(source.version()); if(bom==null) return null;
    return children(bom,source.version().getId(),parentPath);
  }
  public List<BomU9Source> children(TechnicalBomContent bom,Long versionId,String parentPath) {
    var paths=paths(bom,versionId);
    var parent=bom.nodes().stream().filter(node->Objects.equals(paths.get(node.input().hierarchy()),parentPath)).findFirst().orElse(null);
    if(parent==null) return List.of();
    return children(bom, parent.input().hierarchy()).stream().map(node -> {
      var row = new BomU9Source();
      row.setParentMaterialNo(parent.resolvedMaterialCode());
      row.setChildMaterialNo(node.resolvedMaterialCode());
      row.setChildMaterialName(node.input().name());
      row.setChildMaterialSpec(node.input().specification());
      row.setStockUnit(node.purchasingUnit());
      row.setQtyPerParent(node.quantityPerParent());
      row.setParentBaseQty(BigDecimal.ONE);
      var source = node.reference();
      row.setPriceOrgCode(source != null && source.priceOrgCode() != null
          ? source.priceOrgCode() : bom.scope().priceOrgCode());
      // 查副产品用本条直接用料关系的 U9 版本。手填件保留补录版本，不能借用其他版本的废料。
      row.setBomVersion(source != null && !TechnicalBomRows.blank(source.bomVersion())
          ? source.bomVersion() : "TB-" + versionId);
      return row;
    }).toList();
  }
  private static List<TechnicalBomContent.Node> children(TechnicalBomContent bom,String hierarchy) {
    return bom.nodes().stream().filter(node->Objects.equals(hierarchy,TechnicalBomRows.parent(node.input().hierarchy()))).toList();
  }
  private static Map<String,String> paths(TechnicalBomContent bom,Long versionId) {
    var rows=TechnicalBomPreparationSource.rows(bom,versionId,"TECH_INPUT",bom.checkedAt()); var result=new HashMap<String,String>();
    for(int index=0;index<bom.nodes().size();index++) result.put(bom.nodes().get(index).input().hierarchy(),rows.get(index+1).getPath()); return result;
  }
}
