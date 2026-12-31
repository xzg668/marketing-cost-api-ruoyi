package com.sanhua.marketingcost.service.costing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.sanhua.marketingcost.dto.*;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.MaterialLine;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Reference evidence belongs to the module version consumed by this cost. */
@Service
public class TechnicalAmountReferenceReader {
  public record Reference(String source, String model, String materialNo, String name, String period,
      String referenceAmount, String adoptedAmount, String note, List<Map<String,String>> rows) {}
  private static final String VERSION = "lp_quote_tech_data_version";
  private static final String AUX = "lp_quote_tech_aux_item";
  private static final String VERSION_SCOPE = " JOIN lp_quote_tech_product p ON p.id=v.product_id"
      + " JOIN lp_quote_tech_task t ON t.id=p.task_id AND t.business_unit_type=? ";
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final CmsCostSourceEffectiveMapper effective;
  private final CmsCompositionReader cms;

  public TechnicalAmountReferenceReader(JdbcTemplate jdbc, ObjectMapper json,
      CmsCostSourceEffectiveMapper effective, CmsCompositionReader cms) {
    this.jdbc=jdbc; this.json=json; this.effective=effective; this.cms=cms;
  }

  public List<Reference> forCost(MonthlyCostVersionService.Stored saved, CostRunCostItem fee,
      CostAmountComposition composition) {
    String code=fee.getCostCode();
    if (Set.of("OTHER_EXP_PACKAGE","BOM_BUCKET_PACKAGE","BOM_BUCKET_WELD").contains(code)) {
      String module=code.equals("BOM_BUCKET_WELD")?"SOLDER":"PACKAGE";
      var bindings=materialBindings(saved,module);
      var parts=saved.parts().stream().filter(p->bindings.containsKey(p.getPricePrepareItemId())).toList();
      if (!parts.isEmpty()) return materialReferences(saved,parts,module,bindings);
      if (module.equals("PACKAGE") && VERSION.equals(fee.getSourceTable())) {
        var originals=packageItems(saved,fee.getSourceId());
        var rows=composition.rows().stream().filter(row->"PACKAGE_COMPONENT".equals(row.get("kind"))).map(row->{
          Map<String,String> detail=new LinkedHashMap<>(row);
          addOriginalQuantity(detail,originals.get(row.get("packageItemKey")));
          return detail;
        }).toList();
        return List.of(packageReference(versionDocument(saved,fee.getSourceId(),"packaging_json"),rows));
      }
      return List.of();
    }
    boolean wage=Set.of("DIRECT_LABOR","INDIRECT_LABOR").contains(code);
    if (!(wage && VERSION.equals(fee.getSourceTable()) || code.startsWith("AUX_TECH_")
        && (AUX.equals(fee.getSourceTable()) || VERSION.equals(fee.getSourceTable())))) return List.of();
    String module=wage?"SALARY":"AUXILIARY";
    var technical=saved.snapshot()==null?null:saved.snapshot().calculation().technicalInput();
    Long version=technical==null?null:technical.sourceVersionId(module);
    if (VERSION.equals(fee.getSourceTable())) {
      if (version!=null && !version.equals(fee.getSourceId())) return List.of();
      version=fee.getSourceId();
    }
    String table=wage?"lp_quote_tech_salary_item":AUX;
    var args=new ArrayList<Object>();
    args.add(saved.version().getBusinessUnitType());
    String filter;
    if (AUX.equals(fee.getSourceTable())) {
      filter="i.id=?"; args.add(fee.getSourceId());
      if(version!=null) { filter+=" AND i.version_id=?"; args.add(version); }
    } else {
      filter="i.version_id=?"; args.add(version);
    }
    if(wage) { filter+=" AND i.labor_type=?"; args.add(code.equals("DIRECT_LABOR")?"DIRECT":"INDIRECT"); }
    else { filter+=" AND COALESCE(NULLIF(TRIM(i.subject_code),''), CONCAT('LINE_',i.line_no))=?"; args.add(code.substring(9)); }
    var rows=jdbc.queryForList("SELECT i.id,i.amount,i.source_snapshot_json FROM "+table+" i JOIN "
        +VERSION+" v ON v.id=i.version_id"+VERSION_SCOPE+" WHERE "+filter+" ORDER BY i.line_no,i.id",args.toArray());
    var references=new ArrayList<Reference>();
    for (var row:rows) {
      var evidence=tree(row.get("source_snapshot_json"));
      String adopted=decimal(row.get("amount"));
      EffectiveTechnicalDataInput.FinanceSalaryPeriod financePeriod = null;
      BigDecimal surface = null;
      if (technical!=null) {
        long id=((Number)row.get("id")).longValue();
        var amounts=wage?technical.salaryItems().stream().filter(l->Objects.equals(l.id(),id)).map(l->l.amount()).toList()
            :technical.auxiliaryItems().stream().filter(l->Objects.equals(l.id(),id)).map(l->l.amount()).toList();
        if (amounts.size()!=1) continue;
        adopted=decimal(amounts.getFirst());
        if (wage) financePeriod = technical.salaryItems().stream().filter(line -> Objects.equals(line.id(), id))
            .map(EffectiveTechnicalDataInput.SalaryLine::financePeriod).filter(Objects::nonNull).findFirst().orElse(null);
        else surface = technical.auxiliaryItems().stream().filter(line -> Objects.equals(line.id(), id))
            .map(EffectiveTechnicalDataInput.AuxiliaryLine::excludedSurfaceAmount).filter(Objects::nonNull).findFirst().orElse(null);
      }
      var original = expenseReference(evidence,wage,code,financePeriod == null ? adopted : decimal(row.get("amount")),
          saved.version().getBusinessUnitType());
      if (surface != null) original = new Reference(original.source(), original.model(), original.materialNo(),
          original.name(), original.period(), original.referenceAmount(), adopted,
          "已剔除参考成品烧结基座表面处理 " + decimal(surface) + " 元。"
              + Objects.toString(original.note(), ""), original.rows());
      references.add(original);
      if (financePeriod != null) {
        var detail = financePeriod.composition();
        boolean adjusted = "APPROVED_REFERENCE_WAGE".equals(detail.origin());
        references.add(new Reference(adjusted ? "技术审批采用工资" : "财务采用工资", original.model(), financePeriod.materialNo(), original.name(),
            financePeriod.period(), adjusted ? detail.sourceAmount() : adopted, adopted, detail.note(), detail.rows()));
      }
    }
    return references.isEmpty()?List.of(new Reference("技术补录","","","","","",decimal(fee.getAmount()),
        "该成本保存了技术来源，原补录分项暂不可核对。",List.of())):references;
  }

  private Reference expenseReference(JsonNode evidence, boolean wage,String code,String adopted,String unit) {
    if (evidence.path("noIndirectSalary").asBoolean() && code.equals("INDIRECT_LABOR"))
      return new Reference("技术确认无辅助工资","","","","","0",adopted,"",List.of());
    if (wage && evidence.path("manual").isObject()) {
      var manual=evidence.path("manual");
      return new Reference("技术直接填写","","","","",value(manual,"amount"),adopted,value(manual,"note"),List.of());
    }
    var upload=evidence.path("upload");
    if (upload.isObject()) {
      var rows=new ArrayList<Map<String,String>>();
      var lines=wage?upload.path("items"):List.of(upload.path("item"));
      for (var line:lines) {
        var row=new LinkedHashMap<String,String>();
        row.put("sourceRow",value(line,wage?"row":"sheetRow")); row.put("processName",value(line,"processName"));
        row.put("materialName",value(line,wage?"partName":"name")); row.put("amountYuan",value(line,wage?"amountYuan":"amountPerProduct"));
        rows.add(row);
      }
      return new Reference("补录上传原表","","",value(upload,"fileName"),"",
          wage?value(upload,"amountYuan"):value(upload.path("item"),"amountPerProduct"),adopted,value(upload,"sheetName"),rows);
    }
    var ref=evidence.path(wage?"reference":"cms");
    if (!ref.isObject()) return new Reference("技术补录","","","","","",adopted,"该行未保存参考型号或料号。",List.of());
    var item=ref.path(wage?(code.equals("DIRECT_LABOR")?"direct":"indirect"):"item");
    String amount=value(item,wage?"amountYuan":"sourceAmount"), period=value(item,"sourcePeriod");
    String parent=value(ref,"materialNo"), subject=value(item,"subjectCode");
    String table=value(item,"sourceTable"), ids=value(item,"sourceRowIds");
    CostAmountComposition details=loadCms(unit,table,ids,parent,period,subject,amount);
    String label="CMS", note=details.note();
    if (!wage || details.rows().isEmpty() || details.rows().stream().anyMatch(row->row.containsKey("note"))) {
      var source=item.path("sourceId").canConvertToLong()?effective.selectById(item.path("sourceId").longValue()):null;
      boolean sameSource=source!=null && unit.equals(source.getBusinessUnitType()) && parent.equals(source.getParentCode())
          && period.equals(source.getPeriod()) && subject.equals(source.getSubjectCode())
          && sameAmount(source.getAmountYuan(),amount);
      boolean sameLabor=!wage || sameSource && Objects.equals(table,source.getSourceTable())
          && Objects.equals(code.equals("DIRECT_LABOR")?"SALARY_DIRECT":"SALARY_INDIRECT",source.getSourceType())
          && (!ref.hasNonNull("costYear") || Objects.equals(ref.path("costYear").asInt(),source.getCostYear()));
      if (sameSource && sameLabor && source.getSourceRowIds()!=null && !source.getSourceRowIds().equals(ids)) {
        var linked=loadCms(unit,source.getSourceTable(),source.getSourceRowIds(),parent,period,subject,amount);
        if (!linked.rows().isEmpty() && linked.rows().stream().noneMatch(row->row.containsKey("note"))) {
          details=linked;
          label=wage?"CMS 同期核对":"CMS";
          note=(wage?"补录保存的原行号在现库中已变更。":"")+"按补录所引 CMS 来源 #"+source.getId()+" 当前关联的同期原始行核对。"
              +Objects.toString(linked.note(),"");
        }
      }
    }
    return new Reference(label,value(ref,"model"),parent,value(ref,"name"),period,amount,adopted,note,details.rows());
  }

  private CostAmountComposition loadCms(String unit,String table,String ids,String parent,String period,String subject,String amount) {
    var dto=new CostRunCostItemDto();
    var sources=List.of(new CostAmountComposition.Source(table,ids,parent,period,subject,amount));
    dto.setComposition(new CostAmountComposition("SAVED","","",null,"",sources,List.of()));
    cms.complete(List.of(dto),unit);
    return dto.getComposition();
  }

  public List<Reference> forPart(MonthlyCostVersionService.Stored saved, CostRunPartItem part) {
    var bindings=materialBindings(saved,null);
    var line=bindings.get(part.getPricePrepareItemId());
    return line==null?List.of():materialReferences(saved,List.of(part),line.moduleType(),bindings);
  }

  /** A repeated SKU can occupy several BOM positions. Join by the saved preparation and exact technical path. */
  public static Map<Long,MaterialLine> materialBindings(MonthlyCostVersionService.Stored saved,String module) {
    var result=new HashMap<Long,MaterialLine>();
    var snapshot=saved.snapshot();
    if (snapshot==null || snapshot.calculation().technicalInput()==null) return result;
    var segments=new HashMap<String,MaterialLine>();
    for (var line:snapshot.calculation().technicalInput().materialItems()) {
      if ((module==null?Set.of("PACKAGE","SOLDER").contains(line.moduleType()):module.equals(line.moduleType()))
          && line.itemKey()!=null) segments.put(line.sourceSegment(),line);
    }
    if (!segments.isEmpty()) snapshot.preparations().forEach((path,binding)->{
      var line=segments.get(path.substring(path.lastIndexOf('/')+1));
      if (line!=null) {
        result.put(binding.financialItemId(),line);
        result.put(binding.customerItemId(),line);
      }
    });
    return result;
  }

  private List<Reference> materialReferences(MonthlyCostVersionService.Stored saved,List<CostRunPartItem> parts,
      String module,Map<Long,MaterialLine> bindings) {
    var groups=new LinkedHashMap<Long,List<CostRunPartItem>>();
    for (var part:parts) {
      var line=bindings.get(part.getPricePrepareItemId());
      groups.computeIfAbsent(line.versionId(),ignored->new ArrayList<>()).add(part);
    }
    boolean pack=module.equals("PACKAGE");
    var result=new ArrayList<Reference>();
    for (var group:groups.entrySet()) {
      var doc=versionDocument(saved,group.getKey(),pack?"packaging_json":"solder_items_json");
      var sources=new HashMap<String,JsonNode>();
      var originals=pack ? packageItems(saved,group.getKey()) : Map.<String,Map<String,Object>>of();
      if (!pack) for (var item:doc.path("items")) sources.put("SOLDER:"+group.getKey()+":"+value(item,"itemKey"),item.path("evidence"));
      var rows=new ArrayList<Map<String,String>>();
      for (var part:group.getValue()) {
        var line=bindings.get(part.getPricePrepareItemId());
        var original=originals.get(line.itemKey());
        var evidence=pack ? tree(original==null ? null : original.get("source_snapshot_json"))
            : sources.getOrDefault(line.itemKey(),MissingNode.getInstance());
        var row=new LinkedHashMap<String,String>();
        row.put("materialCode",part.getPartCode()); row.put("materialName",line.name());
        row.put("quantity",decimal(part.getQty()));
        row.put("technicalQuantity",decimal(line.quantityPerProduct())); row.put("technicalUnit",line.unit());
        if (pack) addOriginalQuantity(row,original);
        row.put("unitPrice",decimal(part.getUnitPrice())); row.put("amountYuan",decimal(part.getAmount()));
        row.put("referenceQuantity",value(evidence,pack?"sourceQuantity":"sourceQuantityKg"));
        row.put("referenceUnit",row.get("referenceQuantity").isEmpty()?"":pack?value(evidence,"sourceUnit"):"kg");
        row.put("bomPath",pack?value(evidence,"sourcePath"):value(evidence.path("bom"),"path"));
        rows.add(row);
      }
      if (pack) result.add(packageReference(doc,rows));
      else {
        var ref=doc.path("reference");
        result.add(new Reference(ref.isObject()?"U9 焊料 BOM":"技术补录焊料",value(ref,"model"),value(ref,"materialNo"),
            value(ref,"name"),"","","",ref.isObject()?"":"该分项未保存参考成品。",rows));
      }
    }
    return result;
  }
  private Map<String,Map<String,Object>> packageItems(MonthlyCostVersionService.Stored saved,Long version) {
    var items=new HashMap<String,Map<String,Object>>();
    var records=jdbc.queryForList("SELECT i.id,i.quantity,i.original_unit,i.source_snapshot_json FROM lp_quote_tech_package_item i JOIN "
        +VERSION+" v ON v.id=i.version_id"+VERSION_SCOPE+" WHERE i.version_id=?",saved.version().getBusinessUnitType(),version);
    for (var row:records) items.put("PACKAGE:"+version+":"+row.get("id"),row);
    return items;
  }
  private static void addOriginalQuantity(Map<String,String> detail,Map<String,Object> item) {
    detail.put("technicalOriginalQuantity",item==null ? "" : decimal(item.get("quantity")));
    detail.put("technicalOriginalUnit",item==null ? "" : Objects.toString(item.get("original_unit"),""));
  }
  private Reference packageReference(JsonNode doc,List<Map<String,String>> rows) {
    var ref=doc.path("source");
    String parent=value(doc,"parentMaterialNo"),base=value(doc,"parentBaseQuantity");
    return new Reference(ref.isObject()?"U9 包装 BOM":"技术补录包装",value(ref,"topProductModel"),value(doc,"referenceMaterialNo"),
        value(ref,"topProductName"),"","","",(parent.isBlank()?"":"包装母件 "+parent)+(base.isBlank()?"":"　母件底数 "+base),rows);
  }
  private JsonNode versionDocument(MonthlyCostVersionService.Stored saved,Long version,String column) {
    var docs=jdbc.queryForList("SELECT v."+column+" FROM "+VERSION+" v"+VERSION_SCOPE+" WHERE v.id=?",
        String.class,saved.version().getBusinessUnitType(),version);
    return docs.isEmpty()?MissingNode.getInstance():tree(docs.getFirst());
  }
  private JsonNode tree(Object value) {
    if (value!=null) try { var node=json.readTree(value.toString()); if(node!=null) return node; }
    catch (com.fasterxml.jackson.core.JsonProcessingException ignored) { /* Legacy source may lack structured evidence. */ }
    return MissingNode.getInstance();
  }
  private static String value(JsonNode parent,String key) {
    var node=parent.path(key);
    return node.isNumber()?decimal(node.decimalValue()):node.asText("");
  }
  private static boolean sameAmount(BigDecimal amount,String saved) {
    if (amount==null || saved.isBlank()) return false;
    try { return amount.compareTo(new BigDecimal(saved))==0; }
    catch (NumberFormatException ignored) { return false; }
  }
  private static String decimal(Object value) {
    return value instanceof BigDecimal d?d.stripTrailingZeros().toPlainString():Objects.toString(value,"");
  }
}
