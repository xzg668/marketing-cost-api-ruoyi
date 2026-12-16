package com.sanhua.marketingcost.service.electronicdrawing;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.db.OriginalPricingIntegrationTestBase;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.QuoteEffectiveBomNode;
import com.sanhua.marketingcost.mapper.ElectronicDrawingU9UsageMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class DrawingPurchaseUsageIntegrationTest extends OriginalPricingIntegrationTestBase {
  @Autowired JdbcTemplate jdbc;
  @Autowired ElectronicDrawingU9UsageMapper mapper;
  @Autowired ElectronicDrawingPreparationSource source;
  @Autowired org.apache.ibatis.session.SqlSession sql;

  @Test
  void approvedPieceDefaultsRecoverTheMeasuredMaterialForEachParentWithoutChangingTheDrawing() {
    purchased("WG-RING", "CD521 Φ17.1×0.7-B", "千克");
    usage("WG-SLEEVE", "WG-RING", "0.000728", "2", "千克");
    usage("WG-PIPE", "WG-RING", "0.000200", "1", "千克");
    var sleeve = line(1, "WG-SLEEVE", "WG-FZ2", "2", "6");
    var pipe = line(2, "WG-PIPE", "WG-FZ2", "1", "1");
    var result = source.projectCostingRows(List.of(sleeve, pipe), "COMMERCIAL", LocalDate.now());
    assertThat(result).extracting(BomRawHierarchy::getMaterialCode).containsExactly("WG-RING", "WG-RING");
    assertThat(result).extracting(BomRawHierarchy::getFrozenPricingUnit).containsOnly("千克");
    assertThat(result.getFirst().getQtyPerParent()).isEqualByComparingTo("0.000728");
    assertThat(result.getFirst().getQtyPerTop()).isEqualByComparingTo("0.002184");
    assertThat(result.getLast().getQtyPerTop()).isEqualByComparingTo("0.0002");
    assertThat(sleeve.getMaterialCode()).isEqualTo("DRAW-P:WG-FZ2");
    assertThat(sleeve.getQtyPerParent()).isEqualByComparingTo("2");
    assertThat(sleeve.getFrozenPricingUnit()).isEqualTo("件");
  }

  @Test void gramIssueConvertsToKilogramPriceAndChangingItInvalidatesOnlyThatCost() {
    purchased("WG-RING", "CD521 Φ17.1×0.7-B", "千克");
    usage("WG-SLEEVE", "WG-RING", "0.364", "1", "克");
    var row = line(1, "WG-SLEEVE", "WG-FZ2", "2", "2");
    var date = LocalDate.now();
    var projected = source.projectCostingRows(List.of(row), "COMMERCIAL", date).getFirst();
    assertThat(projected.getQtyPerParent()).isEqualByComparingTo("0.000728");
    var parent = new QuoteEffectiveBomNode();
    parent.setNodeKey("1"); parent.setMaterialCode(row.getParentCode());
    var child = new QuoteEffectiveBomNode();
    child.setNodeKey("2"); child.setParentNodeKey("1"); child.setEffectiveMaterialShape("PURCHASE");
    child.setSourceNodePath(row.getPath()); child.setNodePath(row.getPath());
    child.setMaterialCode(row.getMaterialCode()); child.setPriceOrgCode("210"); child.setSourceBomType("E_DRAWING");
    var nodes = List.of(parent, child);
    var before = DrawingPurchaseUsage.revision(mapper, nodes, date);
    assertThat(before).contains("0.000728");
    child.setMaterialCode(projected.getMaterialCode());
    usage("WG-OTHER", "WG-RING", "0.9", "1", "克");
    assertThat(DrawingPurchaseUsage.revision(mapper, nodes, date)).isEqualTo(before);
    jdbc.update("UPDATE lp_bom_u9_source SET qty_per_parent=0.4 WHERE parent_material_no='WG-SLEEVE'");
    sql.clearCache();
    assertThat(DrawingPurchaseUsage.revision(mapper, nodes, date)).isNotEqualTo(before).contains("0.0008");
  }

  @Test void ambiguousOrDifferentDrawingsAndCountedItemsAndCorrectedQuantitiesAreNotMultiplied() {
    purchased("WG-1", "CD521 Φ17.1×0.7-B", "千克");
    purchased("WG-2", "CD521 Φ17.1×0.7-B", "千克");
    purchased("WG-3", "CD521 Φ17.1×0.7-B", "件");
    purchased("WG-4", "CD521 Φ17.1×0.7-A", "千克");
    usage("WG-MULTI", "WG-1", "0.2", "1", "千克");
    usage("WG-MULTI", "WG-2", "0.3", "1", "千克");
    usage("WG-COUNT", "WG-3", "2", "1", "件");
    usage("WG-SPEC", "WG-4", "0.5", "1", "千克");
    usage("WG-CORRECTED", "WG-1", "0.7", "1", "千克");
    var rows = List.of(line(1,"WG-MULTI","WG-M","2","2"),line(2,"WG-COUNT","WG-C","2","2"),
        line(3,"WG-SPEC","WG-S","2","2"),line(4,"WG-CORRECTED","WG-X","2","2"));
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET quantity_unit='千克' WHERE supplement_version_id=7912345 AND source_row_no=4");
    var result = source.projectCostingRows(rows, "COMMERCIAL", LocalDate.now());
    assertThat(result).extracting(BomRawHierarchy::getMaterialCode)
        .containsExactly("DRAW-P:WG-M","DRAW-P:WG-C","DRAW-P:WG-S","DRAW-P:WG-X");
    assertThat(result).allSatisfy(r -> assertThat(r.getQtyPerTop()).isEqualByComparingTo("2"));
  }

  private void purchased(String code, String spec, String unit) {
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,organization_code,material_name,material_spec,
          shape_attr,unit,active_flag,source_type,import_batch_id)
        VALUES(?,'COMMERCIAL','青铜焊环',?,'采购件',?,1,'U9_API','WG')
        """, code,spec,unit);
  }

  private void usage(String parent, String code, String amount, String base, String unit) {
    jdbc.update("""
        INSERT INTO lp_bom_u9_source(import_batch_id,source_type,imported_at,price_org_code,parent_material_no,
          production_unit,bom_purpose,bom_version,bom_status,child_seq,child_type,child_material_no,
          child_material_name,child_material_spec,qty_per_parent,parent_base_qty,issue_unit,stock_unit,u9_is_cost_flag,effective_from)
        SELECT 'WG','U9_API',NOW(),'210',?,'只','主制造','F003','已核准',30,'标准',material_code,
          material_name,material_spec,?,?,?,?,1,'2020-01-01'
        FROM lp_material_master_raw WHERE material_code=? AND organization_code='COMMERCIAL'
        """, parent,amount,base,unit,unit,code);
  }

  private BomRawHierarchy line(int pos, String parent, String drawing, String count, String total) {
    jdbc.update("""
        INSERT INTO lp_electronic_drawing_source_node(supplement_version_id,source_row_no,source_sequence,
           drawing_code,source_name,material,qty,reference_weight,reference_weight_unit,match_status,technical_item_no)
        VALUES(7912345,?,? ,?,'青铜焊环','CD521 Φ17.1×0.7-B Q/ZSH J03.010',?,0.2,'g','TECH_PURCHASE',?)
        """, pos,"W"+pos,drawing,count,drawing);
    Long id=jdbc.queryForObject("SELECT id FROM lp_electronic_drawing_source_node WHERE supplement_version_id=7912345 AND source_row_no=?", Long.class,pos);
    var row = new BomRawHierarchy();
    row.setShapeAttr("采购件");
    row.setIsLeaf(1);
    row.setPriceOrgCode("210");
    row.setSourceType("E_DRAWING");
    row.setSourceCategory(ElectronicDrawingBomScope.DRAWING_NODE);
    row.setSourceLineKey("E_DRAWING|7912345|"+pos);
    row.setParentCode(parent);
    row.setPath("/TOP/ED:819/ED:"+id+"/");
    row.setMaterialName("青铜焊环");
    row.setMaterialCode("DRAW-P:"+drawing);
    row.setMaterialSpec(ElectronicDrawingSupplyMode.priceSpecification("PURCHASE",drawing));
    row.setFrozenPricingUnit("件");
    row.setQtyPerParent(new BigDecimal(count));
    row.setQtyPerTop(new BigDecimal(total));
    return row;
  }
}
