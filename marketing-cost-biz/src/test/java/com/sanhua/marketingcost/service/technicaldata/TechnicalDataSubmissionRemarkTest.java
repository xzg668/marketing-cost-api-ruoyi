package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.entity.QuoteTechAuxItem;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechPackageItem;
import com.sanhua.marketingcost.entity.QuoteTechSalaryItem;
import com.sanhua.marketingcost.entity.QuoteTechSubmission;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TechnicalDataSubmissionRemarkTest {
  private final ObjectMapper json = new ObjectMapper();
  private final TechnicalDataVersionContentCodec codec = new TechnicalDataVersionContentCodec(json);
  private final TechnicalDataSubmissionRemark remarks = new TechnicalDataSubmissionRemark(json);

  @ParameterizedTest @ValueSource(strings={"REFERENCE","UPLOAD"})
  void completeBomUsesFrozenReferenceOrUploadRowsWithoutLegacyDrawingContent(String mode) throws Exception {
    var submission=fixture();submission.setModuleTypesJson("[\"DRAWING_BOM\"]");var root=tree(submission);
    var supplements=(ObjectNode)root.path("supplements");supplements.remove("drawingBom");
    var bom=supplements.putObject("technicalBom").put("entryMode",mode);
    bom.putObject("reference").put("productCode","已核算成品008");bom.putObject("upload").put("fileName","实际BOM.xlsx");
    var node=bom.putArray("nodes").addObject().put("resolvedMaterialCode","C001");
    node.putObject("input").put("hierarchy","1.1").put("quantity","3.123456789").put("unit","只");
    submission.setContentSnapshotJson(root.toString());
    String source="REFERENCE".equals(mode)?"参考成品已核算成品008":"上传实际BOM.xlsx";
    assertThat(remarks.generate("新成品",submission)).contains("BOM补录[",source,"1.1 C001×3.123456789只/母件").doesNotContain("图库","null");
    assertThat(remarks.generateBrief("新成品",submission)).contains(source,"1项明细");
    if ("UPLOAD".equals(mode)) {
      bom.withObject("/upload").put("fileName", "12.34元_正式BOM.xlsx");
      submission.setContentSnapshotJson(root.toString());
      assertThat(remarks.generate("新成品", submission)).contains("上传BOM文件", "3.123456789只").doesNotContain("12.34");
      assertThat(remarks.generateBrief("新成品", submission)).contains("上传BOM文件", "1项明细").doesNotContain("12.34");
    }
    bom.withArray("nodes").removeAll();submission.setContentSnapshotJson(root.toString());
    assertThatThrownBy(()->remarks.generate("新成品",submission)).hasMessageContaining("完整BOM没有实际明细");
  }

  @Test void manufacturingSummaryIncludesDrawingSupplyDecisionsWithoutManualRawMaterials() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"MANUFACTURING\"]");
    var root = tree(submission);
    var manufacturing = (ObjectNode) root.at("/supplements/manufacturing");
    manufacturing.putArray("supplies").addObject().put("mode", "PURCHASE").put("itemNo", "301300203");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generateBrief("P1", submission)).contains("1项原料，1项供货确认");
    manufacturing.putArray("items");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("型号：YCQC06H802", submission)).contains("制造件原材料[1项供货确认]");
    assertThat(remarks.generateBrief("型号：YCQC06H802", submission)).contains("制造件原材料[1项供货确认]");
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void plateVacuumRemarkShowsTheTechnicianDecisionWithoutAnyPrices(boolean required) throws Exception {
    var submission=fixture();
    submission.setModuleTypesJson("[\"SOLDER\"]");
    var root=tree(submission);
    var solder=((ObjectNode)root.path("supplements")).putObject("solder").put("entryMode",TechnicalVacuumPower.ONLY);
    solder.putArray("items");
    var decision=solder.putObject("vacuum").put("model","S11AH-62L").put("required",required);
    if (required) decision.put("quantity",240);
    submission.setContentSnapshotJson(root.toString());
    var expected=required?"真空炉用电，满炉数240":"无需真空炉用电";
    assertThat(remarks.generate("S11AH-62L",submission)).contains(expected).doesNotContain("元","单价");
    assertThat(remarks.generateBrief("S11AH-62L",submission)).contains(expected).doesNotContain("元","单价");
  }

  @Test void auxiliarySnapshotReportsPowerEvenWhenNoAuxiliaryAmountIsRequested() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"AUXILIARY\"]");
    var root = tree(submission);
    for (var module : root.at("/details/modules")) {
      if ("AUXILIARY".equals(module.path("moduleType").asText())) {
        var snapshot = ((ObjectNode)module).objectNode();
        snapshot.putObject("vacuum").put("model","S60BH-126HZ-04").put("required",true).put("quantity",240);
        ((ObjectNode) module).put("referenceSnapshotJson", snapshot.toString());
      }
    }
    ((ObjectNode)root.path("details")).putArray("auxiliaryItems");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).contains("辅料[真空炉用电，满炉数240]").doesNotContain("焊料", "元");
    assertThat(remarks.generateBrief("P1", submission)).contains("辅料[真空炉用电，满炉数240]");
  }

  @Test void coveredModulesUseFrozenBomEvidenceWithoutRequiringDuplicateInputs() throws Exception {
    var submission=fixture();submission.setModuleTypesJson("[\"MANUFACTURING\",\"AUXILIARY\",\"SOLDER\"]");var root=tree(submission);
    ((ObjectNode)root.path("supplements")).remove(List.of("manufacturing","solder"));
    for(var module:root.at("/details/modules")) if(TechnicalBomModuleCoverage.TYPES.contains(module.path("moduleType").asText()))
      ((ObjectNode)module).put("referenceSourceType",TechnicalBomModuleCoverage.SOURCE).put("referenceFingerprint","frozen-bom")
          .put("referenceSnapshotJson","{\"productId\":1,\"bomFingerprint\":\"frozen-bom\"}");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1",submission)).contains("制造件原材料[随完整BOM提供]","辅料[随完整BOM提供]","焊料[随完整BOM提供]");
    assertThat(remarks.generateBrief("P1",submission)).contains("随完整BOM提供");
  }

  @Test void specificationPricesRetainIdentityInFullAndBriefOaRemarks() throws Exception {
    var submission=fixture();submission.setModuleTypesJson("[\"PRICE\"]");var root=tree(submission);
    for(var row:root.at("/supplements/prices/items")) ((ObjectNode)row).put("specification","BOX-"+row.path("materialNo").asText()).put("materialNo","");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1",submission)).contains("规格BOX-R001","规格BOX-C001");
    assertThat(remarks.generateBrief("P1",submission)).contains("规格BOX-R001");
  }

  @Test void sharedSpecificationPriceMatchesFrozenOwnerByEntryIdentity() throws Exception {
    var submission=sharedPriceFixture(false);var root=tree(submission);
    for(var module:root.at("/details/modules")) if("PRICE".equals(module.path("moduleType").asText())) {
      var reference=(ObjectNode)json.readTree(module.path("referenceSnapshotJson").asText());
      for(var item:reference.at("/requirements/items")) ((ObjectNode)item).put("materialNo","").put("specification","BOX-A").put("itemKey","SPEC-A");
      for(var owner:reference.path("owners")) ((ObjectNode)owner).put("materialNo","").put("itemKey","SPEC-A");
      ((ObjectNode)module).put("referenceSnapshotJson",reference.toString());
    }
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1",submission)).contains("引用已有补录价格：规格BOX-A");
    assertThat(remarks.generateBrief("P1",submission)).contains("引用1项已有价格");
  }

  @Test void keepsHighPrecisionFeesOnlyInTheFrozenSubmission() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"PROFILE\"]");
    var root = tree(submission);
    var fee = "999999999900.999999";
    var fees = TechnicalDataProductFeeRules.parse(null, fee, fee, fee, fee);
    ((ObjectNode) root.path("supplements")).set("productFees", json.readTree(codec.productFeesJson(fees)));
    submission.setContentSnapshotJson(root.toString());
    for (String remark : List.of(remarks.generate("P1", submission), remarks.generateBrief("P1", submission))) {
      assertThat(remark).contains("属性新品", "工装费", "模具费", "认证费", "折旧费").doesNotContain(fee, "元", "CNY");
    }
    assertThat(tree(submission).at("/supplements/productFees/unitToolingFee").asText()).isEqualTo(fee);
  }

  @Test void feeOnlyProfileKeepsFeeNamesWithoutPropertyOrAmounts() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"PROFILE\"]");
    var root = tree(submission);
    ((ObjectNode) root.path("details")).remove("productProperty");
    var supplements = (ObjectNode) root.path("supplements");
    var facts = supplements.putObject("sources").putArray("modules");
    facts.addObject().put("moduleType", "PROFILE").put("reasonCode", "JJB_PRODUCT_FEES_REQUESTED");
    submission.setContentSnapshotJson(root.toString());
    for (String remark : List.of(remarks.generate("P1", submission), remarks.generateBrief("P1", submission))) {
      assertThat(remark).isEqualTo("产品P1：产品资料[工装费、模具费、认证费]。");
    }
    facts.removeAll();
    submission.setContentSnapshotJson(root.toString());
    assertThatThrownBy(() -> remarks.generate("P1", submission)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void rendersAllNineModulesFromTheProductionSnapshotFormat() throws Exception {
    var submission = fixture();
    String result = remarks.generate("1053900000078", submission);
    assertThat(result).startsWith("产品1053900000078：产品资料[")
        .contains("属性新品", "工装费、模具费、认证费",
            "电子图库明细表[", "P001/阀体→C001/铜管", "数量2只/母件", "重量5g", "材质铜",
            "制造件原材料[M001→R001，净长18.5mm，毛重0.004kg，用量0.002kg/制造件]",
            "包装[参考PK-REF，母件PK001×0.5/产品", "纸箱BOX001×2张/组件",
            "辅料[", "清洗剂", "科目6601", "参考料号AUX-REF",
            "焊料[参考料号SOLDER-REF，S001用量0.0001kg/产品]",
            "工资[参考料号SAL-REF，直接人工，辅助人工]",
            "净损失率[2.345%]", "不含税单价（按kg）",
            "不含税公式（按只）=铜价*毛重+加工费", "下料重1.23456789克", "净重1.1克", "备注小批量")
        .doesNotContain("元", "CNY", "工装1.2", "模具0", "认证2.3", "0.28", "1.25", "0.3", "0.0000123", "加工费0", "代理费0.002");
    assertThat(result).doesNotContain("sourceReference", "fingerprint", "schemaVersion", "READY", "9999", "900.99", "9.99", "null", "\n", "E-");
    assertThat(result.length()).as("九模块样例通过紧凑格式控制长度，未截断任何明细").isLessThan(1100);
  }

  @Test void sharedPriceOnlySubmissionUsesTheFrozenReferenceInsteadOfRequiringDuplicatePrices() throws Exception {
    var submission = sharedPriceFixture(false);
    assertThat(remarks.generate("1064100050090", submission)).contains("301240123", "引用已有补录价格").doesNotContain("无明细");
    assertThat(remarks.generateBrief("1064100050090", submission)).contains("引用1项已有价格");
  }

  @Test void mixedPriceSubmissionDescribesBothPersonalAndSharedItems() throws Exception {
    var submission = sharedPriceFixture(true);
    assertThat(remarks.generate("1064100050090", submission)).contains("不含税单价", "301240123", "引用已有补录价格");
    assertThat(remarks.generateBrief("1064100050090", submission)).contains("自填2项", "引用1项");
  }

  @Test void emptyPriceWithoutValidFrozenSharedSourceStillFails() throws Exception {
    var submission = sharedPriceFixture(false);
    var root = tree(submission);
    for (var module : root.at("/details/modules")) if ("PRICE".equals(module.path("moduleType").asText()))
      ((ObjectNode) module).putNull("referenceSnapshotJson");
    submission.setContentSnapshotJson(root.toString());
    assertThatThrownBy(() -> remarks.generate("P1", submission)).hasMessageContaining("无法生成补录说明");
    assertThatThrownBy(() -> remarks.generateBrief("P1", submission)).hasMessageContaining("无法生成补录说明");
  }

  private QuoteTechSubmission sharedPriceFixture(boolean mixed) throws Exception {
    var submission = fixture(); submission.setModuleTypesJson("[\"PRICE\"]"); var root = tree(submission);
    if (!mixed) ((ObjectNode) root.at("/supplements/prices")).putArray("items");
    var reference = json.readTree("""
        {"requirements":{"items":[{"materialNo":"301240123","status":"SHARED","organizationCode":"210","unit":"千克","currency":"CNY"}],"issues":[]},
         "owners":[{"materialNo":"301240123","productId":14,"versionId":7,"organizationCode":"210","unit":"千克","currency":"CNY"}]}
        """);
    for (var module : root.at("/details/modules")) if ("PRICE".equals(module.path("moduleType").asText()))
      ((ObjectNode) module).put("referenceSourceType", "TECH_PRICE_SHARED").put("referenceSnapshotJson", reference.toString());
    submission.setContentSnapshotJson(root.toString()); return submission;
  }

  @Test void threeProductsWithSevenModulesAndSharedPricesProduceOneValidOaRemark() throws Exception {
    var own = fixture(); var shared1 = sharedPriceFixture(false); var shared2 = sharedPriceFixture(false);
    String scope = "[\"PROFILE\",\"MANUFACTURING\",\"PACKAGE\",\"AUXILIARY\",\"SOLDER\",\"SALARY\",\"PRICE\"]";
    for (var entry : List.of(own, shared1, shared2)) entry.setModuleTypesJson(scope);
    String legacy = remarks.generateBrief("1064100050088", own) + remarks.generateBrief("1064100050090", shared1) + remarks.generateBrief("1064100050089", shared2);
    assertThat(legacy.length()).isGreaterThan(200);
    var entries = List.of(new TechnicalDataSubmissionRemark.SubmittedProduct("1064100050088", own),
        new TechnicalDataSubmissionRemark.SubmittedProduct("1064100050090", shared1),
        new TechnicalDataSubmissionRemark.SubmittedProduct("1064100050089", shared2));
    String remark = remarks.generateDocument(entries);
    com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowClient.validateRemark(remark);
    assertThat(remark).contains("3个产品", "制造件", "价格", "自填2项", "引用2项", "补录工作台");
    assertThat(tree(shared1).at("/supplements/prices/items")).isEmpty();
  }

  @Test void onlyIncludesThisPersonsSubmittedModulesInBusinessOrder() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"NET_LOSS\",\"SALARY\"]");
    assertThat(remarks.generate("P1", submission)).isEqualTo(
        "产品P1：工资[参考料号SAL-REF，直接人工，辅助人工]；净损失率[2.345%]。");
  }

  @Test void omitsBothSubmittedAndReferenceAmounts() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"AUXILIARY\",\"SALARY\"]");
    for (String remark : List.of(remarks.generate("P1", submission), remarks.generateBrief("P1", submission))) {
      assertThat(remark).contains("清洗剂", "直接人工", "辅助人工")
          .doesNotContain("元", "0.28", "1.25", "0.3", "9.99", "900.99", "9999");
    }
  }

  @Test void keepsZeroRatesAndPreciseWeightsWithoutExposingPricesOrFees() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"NET_LOSS\",\"PRICE\"]");
    ObjectNode root = tree(submission);
    ((ObjectNode) root.at("/supplements/netLoss")).put("rate", BigDecimal.ZERO);
    ((ObjectNode) root.at("/supplements/prices/items/0")).put("unitPrice", new BigDecimal("123456789.123456789123"));
    ((ObjectNode) root.at("/supplements/prices/items/1/parameters")).putNull("netWeight");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).contains("净损失率[0%]", "下料重1.23456789克")
        .doesNotContain("123456789.123456789123", "加工费0", "代理费0.002", "元", "净重0", "null");
  }

  @Test void usesOriginalQuantityUnitsWithoutApplyingPackagingParentQuantityTwice() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"PACKAGE\"]");
    assertThat(remarks.generate("P1", submission)).contains("母件PK001×0.5/产品", "纸箱BOX001×2张/组件")
        .doesNotContain("BOX001×1张/组件", "单价", "金额");
  }

  @Test void newPackagingShowsBaseAndOriginalUsageInOaRemark() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"PACKAGE\"]");
    var root = tree(submission);
    ((ObjectNode) root.at("/supplements/packaging"))
        .put("quantityBasis", "PACKAGE_PARENT").put("parentBaseQuantity", 150).putNull("parentQuantity");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).contains("母件底数150件产品", "纸箱BOX001×2张/组件")
        .doesNotContain("null", "×0.5/产品");
    assertThat(remarks.generateBrief("P1", submission)).contains("母件底数150，子件1项");
  }

  @Test void fourU9PackageChildrenFitOaRemarkWithoutLosingQuantities() throws Exception {
    var submission = fixture(); submission.setModuleTypesJson("[\"PACKAGE\"]");
    ObjectNode root = tree(submission);
    ((ObjectNode) root.at("/supplements/packaging"))
        .put("referenceMaterialNo", "1008900002049")
        .put("parentMaterialNo", "9830000025611")
        .put("parentQuantity", 2);
    var rows = ((ObjectNode) root.get("details")).putArray("packageItems");
    String[][] children = {{"250012749", "外包装箱", "1"}, {"250021194", "隔档", "2"},
        {"250030751", "垫板", "3"}, {"250090015", "塑料袋", "8"}};
    for (String[] child : children) {
      rows.addObject().put("componentMaterialNo", child[0]).put("componentName", child[1])
          .put("quantity", new BigDecimal(child[2])).put("originalUnit", "只")
          .put("sourceSnapshotJson", "{}");
    }
    submission.setContentSnapshotJson(root.toString());
    String remark = remarks.generate("1099999003001", submission);
    assertThat(remark.codePointCount(0, remark.length())).isLessThanOrEqualTo(200);
    assertThat(remark).contains("参考1008900002049", "母件9830000025611×2/产品",
        "外包装箱250012749×1只/组件", "隔档250021194×2只/组件",
        "垫板250030751×3只/组件", "塑料袋250090015×8只/组件");
  }

  @Test void noCodePackageChildKeepsItsModelAndSpecification() throws Exception {
    var submission = fixture(); submission.setModuleTypesJson("[\"PACKAGE\"]");
    ObjectNode root = tree(submission);
    var item = (ObjectNode) root.at("/details/packageItems/0");
    item.putNull("componentMaterialNo");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).contains("纸箱/BOX-M/20×30×2张/组件");
  }

  @Test void uploadedSalaryKeepsSeparateIndirectReferenceWithoutFenOrYuan() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"SALARY\"]");
    ObjectNode root = tree(submission);
    ((ObjectNode) root.at("/details/salaryItems/0")).put("sourceSnapshotJson", """
        {"laborType":"DIRECT","reference":null,"upload":{"amountFen":"125","amountYuan":"1.25"}}
        """);
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).isEqualTo(
        "产品P1：工资[直接人工，辅助人工(参考料号SAL-REF)]。");
  }

  @Test void drawingCanHaveUnmatchedMaterialsAndNoQuantityUnitAsInProduction() throws Exception {
    var submission = fixture(); submission.setModuleTypesJson("[\"DRAWING_BOM\"]");
    ObjectNode root = tree(submission);
    for (var row : root.at("/supplements/drawingBom/nodes")) {
      ((ObjectNode) row).putNull("unit").putNull("materialNo");
    }
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).contains("阀体→铜管", "数量2/母件")
        .doesNotContain("2只", "2kg", "null");
  }

  @Test void briefRemarkKeepsFourActualChangesWithinOaLimitForLargeDrawing() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"PROFILE\",\"DRAWING_BOM\",\"AUXILIARY\",\"SOLDER\"]");
    ObjectNode root = tree(submission);
    var drawing = (ObjectNode) root.at("/supplements/drawingBom");
    drawing.putObject("evidence").put("drawingNo", "RFGB08-0.35-1528");
    var nodes = (com.fasterxml.jackson.databind.node.ArrayNode) drawing.get("nodes");
    for (int index = 2; index < 25; index++) {
      nodes.addObject().put("itemKey", "child-" + index).put("parentItemKey", "root")
          .put("name", "图库零件" + index).put("quantityPerParent", 1);
    }
    submission.setContentSnapshotJson(root.toString());

    String full = remarks.generate("1053900000078", submission);
    String brief = remarks.generateBrief("1053900000078", submission);
    assertThat(full.codePointCount(0, full.length())).isGreaterThan(200);
    assertThat(brief.codePointCount(0, brief.length())).isLessThanOrEqualTo(200);
    assertThat(brief).contains("属性新品", "工装费、模具费、认证费",
        "图号RFGB08-0.35-1528，25项明细", "清洗剂", "S001×0.0001kg/件").doesNotContain("元", "0.28", "认证2.3");
    assertThat(remarks.generateDocument(List.of(new TechnicalDataSubmissionRemark.SubmittedProduct("1053900000078", submission))))
        .isEqualTo(brief);
  }

  @Test void aFormulaDoesNotRequireUnfilledOptionalParameters() throws Exception {
    var submission = fixture(); submission.setModuleTypesJson("[\"PRICE\"]");
    ObjectNode root = tree(submission);
    ((ObjectNode) root.at("/supplements/prices/items/1")).putNull("parameters").put("formula", "铜价*0.002");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).contains("不含税公式（按只）")
        .doesNotContain("铜价*0.002", "下料重", "加工费0", "null");
  }

  @ParameterizedTest
  @ValueSource(ints = {6, 7, 8})
  void sixToEightModulesRetainActualValuesWithinOaLimit(int moduleCount) throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson(moduleCount == 8
        ? "[\"PROFILE\",\"DRAWING_BOM\",\"MANUFACTURING\",\"PACKAGE\",\"AUXILIARY\",\"SOLDER\",\"SALARY\",\"NET_LOSS\"]"
        : moduleCount == 7
        ? "[\"PROFILE\",\"DRAWING_BOM\",\"PACKAGE\",\"AUXILIARY\",\"SOLDER\",\"SALARY\",\"NET_LOSS\"]"
        : "[\"PROFILE\",\"DRAWING_BOM\",\"PACKAGE\",\"AUXILIARY\",\"SOLDER\",\"SALARY\"]");
    ObjectNode root = tree(submission);
    root.withObject("/details").put("productProperty", "非标品");
    root.withObject("/supplements/drawingBom/evidence").put("drawingNo", "RFGB08-0.35-1528");
    var drawing = (com.fasterxml.jackson.databind.node.ArrayNode) root.at("/supplements/drawingBom/nodes");
    for (int index = 2; index < 25; index++) drawing.addObject().put("itemKey", "child-" + index)
        .put("parentItemKey", "root").put("name", "图库零件" + index).put("quantityPerParent", 1);
    root.withObject("/supplements/packaging").put("parentMaterialNo", "9830000025611").put("parentQuantity", 2);
    var packages = root.withObject("/details").putArray("packageItems");
    for (int index = 0; index < 4; index++) packages.addObject();
    root.withObject("/details/auxiliaryItems/0").put("auxiliaryName", "其他辅料").put("amount", new BigDecimal("0.06"));
    root.withObject("/supplements/solder/items/0").put("materialNo", "209900282").put("quantityPerProduct", new BigDecimal("0.0005")).put("unit", "千克");
    root.withObject("/details/salaryItems/0").put("amount", new BigDecimal("12.583245"));
    root.withObject("/details/salaryItems/1").put("amount", new BigDecimal("0.322200"));
    root.withObject("/supplements/netLoss").put("rate", new BigDecimal("0.00475"));
    submission.setContentSnapshotJson(root.toString());

    String brief = remarks.generateBrief("1099999015001", submission);
    assertThat(brief.codePointCount(0, brief.length())).isLessThanOrEqualTo(200);
    assertThat(brief).contains("属性非标品", "工装费、模具费、认证费",
        "RFGB08-0.35-1528，25项明细", "母件9830000025611×2，子件4项",
        "其他辅料", "209900282×0.0005千克/件", "工资[直接人工，辅助人工]")
        .doesNotContain("元", "0.06", "12.583245", "0.3222");
    if (moduleCount >= 7) assertThat(brief).contains("净损失率[0.475%]");
    if (moduleCount == 8) assertThat(brief).contains("制造件原材料[1项原料]");
    assertThat(brief).doesNotContain("...", "省略", "参考料号");
  }

  @Test void differentSalaryReferencesRemainAttachedToTheirLaborTypes() throws Exception {
    var submission = fixture(); submission.setModuleTypesJson("[\"SALARY\"]");
    ObjectNode root = tree(submission);
    ((ObjectNode) root.at("/details/salaryItems/1")).put("sourceSnapshotJson", "{\"reference\":{\"materialNo\":\"INDIRECT-REF\"}}");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).isEqualTo(
        "产品P1：工资[直接人工(参考料号SAL-REF)，辅助人工(参考料号INDIRECT-REF)]。");
  }

  @Test void sourceMetadataAndUnsubmittedModulesDoNotLeakIntoRemark() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"NET_LOSS\"]");
    ObjectNode root = tree(submission);
    ((ObjectNode) root.at("/supplements/netLoss")).putObject("reference").putObject("source").put("materialNo", "LOSS-REF").put("rate", new BigDecimal("0.99"));
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).isEqualTo("产品P1：净损失率[2.345%，参考料号LOSS-REF]。");
  }

  @Test void everyLineIsRetainedEvenWhenManyMaterialsAreSubmitted() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"SOLDER\"]");
    ObjectNode root = tree(submission);
    var items = ((ObjectNode) root.at("/supplements/solder")).putArray("items");
    for (int index = 0; index < 100; index++) items.addObject().put("materialNo", "SOLDER-" + index)
        .put("quantityPerProduct", new BigDecimal("0.00000001")).put("unit", "kg");
    submission.setContentSnapshotJson(root.toString());
    String result = remarks.generate("P1", submission);
    assertThat(result).contains("SOLDER-0用量0.00000001kg/产品", "SOLDER-99用量0.00000001kg/产品")
        .doesNotContain("...", "省略", "等");
    assertThat(result.split("kg/产品", -1)).hasSize(101);
  }

  @Test void oaDocumentCanUseBriefRemarkWhenTechnicianConfirmedNoSolder() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"PROFILE\",\"DRAWING_BOM\",\"MANUFACTURING\",\"PACKAGE\",\"AUXILIARY\",\"SOLDER\",\"SALARY\",\"NET_LOSS\"]");
    var root = tree(submission);
    root.withObject("/supplements").putObject("solder").put("entryMode", "NONE").putArray("items");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("ZJFR-A22168-023", submission)).hasSizeGreaterThan(200);
    var text = remarks.generateDocument(List.of(new TechnicalDataSubmissionRemark.SubmittedProduct("ZJFR-A22168-023", submission)));
    assertThat(text).contains("焊料[不需要焊料]").doesNotContain("元").hasSizeLessThanOrEqualTo(200);
    assertThat(remarks.generate("ZJFR-A22168-023", submission)).contains("焊料[不需要焊料]").doesNotContain("元");
  }

  @Test void emptyManualSolderIsStillMissingAndNoneCannotCarryRows() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"SOLDER\"]");
    var root = tree(submission);
    var solder = root.withObject("/supplements").putObject("solder").put("entryMode", "MANUAL");
    solder.putArray("items");
    submission.setContentSnapshotJson(root.toString());
    assertThatThrownBy(() -> remarks.generate("P1", submission)).hasMessageContaining("焊料没有实际明细");

    solder.put("entryMode", "NONE").withArray("items").addObject().put("materialNo", "S001");
    submission.setContentSnapshotJson(root.toString());
    assertThatThrownBy(() -> remarks.generateBrief("P1", submission)).hasMessageContaining("不需要焊料");
  }

  @Test void documentFormattingFailureUsesShortRemarkForTheValidatedSubmission() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"AUXILIARY\"]");
    var root = tree(submission);
    root.withObject("/details/auxiliaryItems/0").remove("amount");
    submission.setContentSnapshotJson(root.toString());
    assertThatThrownBy(() -> remarks.generate("P1", submission)).isInstanceOf(IllegalArgumentException.class);
    var document = List.of(new TechnicalDataSubmissionRemark.SubmittedProduct("P1", submission));
    assertThat(remarks.generateDocument(document)).isEqualTo("本次提交1个产品的补录资料。完整资料见补录工作台。");
  }

  @Test void absentDisplayIdentityUsesTheSubmittedProductLine() throws Exception {
    var product = new com.sanhua.marketingcost.entity.QuoteTechProduct();
    product.setOaFormItemId(824L);
    assertThat(new TechnicalDataSubmissionRemark.SubmittedProduct(product, fixture()).productLabel()).isEqualTo("明细行824");
  }

  @Test void repeatedGenerationReadsFrozenJsonWithoutMutatingSubmission() throws Exception {
    var submission = fixture();
    String frozen = submission.getContentSnapshotJson();
    String before = remarks.generate("P1", submission);
    ObjectNode unrelatedDraft = tree(submission);
    ((ObjectNode) unrelatedDraft.at("/details/salaryItems/0")).put("amount", 100);
    assertThat(remarks.generate("P1", submission)).isEqualTo(before);
    assertThat(submission.getContentSnapshotJson()).isEqualTo(frozen);
  }

  @ParameterizedTest @ValueSource(strings = {"[]", "[\"UNKNOWN\"]", "[\"SALARY\",\"SALARY\"]", "{}", "[null]"})
  void rejectsInvalidSubmissionScope(String modules) throws Exception {
    var submission = fixture(); submission.setModuleTypesJson(modules);
    assertThatThrownBy(() -> remarks.generate("P1", submission)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void rejectsScopeMissingFromTheFrozenSnapshot() throws Exception {
    var submission = fixture();
    ObjectNode root = tree(submission);
    ((ObjectNode) root.get("details")).putArray("modules");
    submission.setContentSnapshotJson(root.toString());
    assertThatThrownBy(() -> remarks.generate("P1", submission)).hasMessageContaining("与冻结快照不一致");
  }

  @ParameterizedTest @ValueSource(strings = {"{", "null", "{\"schemaVersion\":1}", "{\"schemaVersion\":2}"})
  void rejectsMalformedOrUnsupportedSnapshot(String value) throws Exception {
    var submission = fixture(); submission.setContentSnapshotJson(value);
    assertThatThrownBy(() -> remarks.generate("P1", submission)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void missingAmountIsAnErrorRatherThanZero() throws Exception {
    var submission = fixture(); submission.setModuleTypesJson("[\"SALARY\"]");
    ObjectNode root = tree(submission);
    ((ObjectNode) root.at("/details/salaryItems/0")).putNull("amount");
    submission.setContentSnapshotJson(root.toString());
    assertThatThrownBy(() -> remarks.generate("P1", submission)).hasMessageContaining("amount数值缺失");
  }

  @Test void normalizesLineBreaksAndPreservesNonFinancialNotesAndUnits() throws Exception {
    var submission = fixture(); submission.setModuleTypesJson("[\"PRICE\"]");
    ObjectNode root = tree(submission);
    ((ObjectNode) root.at("/supplements/prices/items/0")).put("currency", "USD").put("notes", "试制\n 小批量\t报价");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate(" P1\n ", submission)).startsWith("产品P1：").contains("按kg", "备注试制 小批量 报价")
        .doesNotContain("USD", "0.0000123", "\n", "\t");
  }

  @Test void directPackageMultipleAuxiliariesAndNoSolderKeepTheRateAndTheFrozenAmounts() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"PACKAGE\",\"AUXILIARY\",\"SOLDER\",\"NET_LOSS\"]");
    var root = tree(submission);
    root.withObject("/supplements").putObject("packaging")
        .put("entryMode", "DIRECT_AMOUNT").put("directAmount", new BigDecimal("2.3"));
    root.withObject("/supplements").putObject("solder").put("entryMode", "NONE").putArray("items");
    root.withObject("/details").withArray("auxiliaryItems").addObject()
        .put("auxiliaryName", "胶水").put("amount", new BigDecimal("0.14"));
    submission.setContentSnapshotJson(root.toString());
    var full = remarks.generate("1131900061207", submission);
    var brief = remarks.generateBrief("1131900061207", submission);
    assertThat(full).contains("清洗剂", "胶水");
    assertThat(brief).contains("辅料[2项辅料]");
    for (String text : List.of(full, brief)) {
      assertThat(text).contains("产品1131900061207", "包装[直接填写包装费用]", "焊料[不需要焊料]", "净损失率[2.345%]")
          .doesNotContain("元", "费用2.3", "0.14", "0.28", "0.42");
    }
    assertThat(submission.getContentSnapshotJson()).isEqualTo(root.toString());
  }

  @Test void singleFixedPriceAndFormulaConstantsDoNotExposeAmounts() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"PRICE\"]");
    var root = tree(submission);
    var prices = root.withObject("/supplements/prices").withArray("items");
    ((ObjectNode) prices.get(1)).put("formula", "铜价*毛重+12.873").put("notes", "加工费8.456元/只");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("P1", submission)).contains("下料重1.23456789克", "净重1.1克", "不含税公式")
        .doesNotContain("12.873", "8.456", "代理费0.002", "元");
    prices.remove(1);
    submission.setContentSnapshotJson(root.toString());
    for (String text : List.of(remarks.generate("P1", submission), remarks.generateBrief("P1", submission))) {
      assertThat(text).contains("R001", "不含税单价", "kg").doesNotContain("0.0000123", "元");
    }
  }

  @Test void freeTextCannotReintroduceMarkedAmountsOrHideOrdinaryTechnicalNumbers() throws Exception {
    var submission = fixture();
    submission.setModuleTypesJson("[\"DRAWING_BOM\",\"AUXILIARY\",\"PRICE\"]");
    var root = tree(submission);
    root.withObject("/supplements/drawingBom/nodes/1").put("sourceRemark", "按图 0.16mm，单价￥1.045");
    root.withObject("/details/auxiliaryItems/0").put("remark", "试制50件，费用 7.89");
    root.withObject("/supplements/prices/items/0").put("notes", "CNY 987.65，厚度0.85mm");
    submission.setContentSnapshotJson(root.toString());
    assertThat(remarks.generate("型号：RFGB08-0.35-1528", submission))
        .contains("RFGB08-0.35-1528", "按图 0.16mm", "试制50件", "厚度0.85mm")
        .doesNotContain("1.045", "7.89", "987.65", "￥", "CNY");
  }

  private ObjectNode tree(QuoteTechSubmission submission) throws Exception {
    return (ObjectNode) json.copy().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .readTree(submission.getContentSnapshotJson());
  }

  /** 使用生产 codec 构造冻结报文，避免测试自造另一套字段结构。 */
  private QuoteTechSubmission fixture() throws Exception {
    var version = new QuoteTechDataVersion();
    version.setContentSchemaVersion(2); version.setProductModel("MODEL-1"); version.setProductProperty("新品");
    version.setProductFeesJson("""
        {"includesNewToolingMouldCertificationFee":true,"unitToolingFee":1.20,"unitMouldFee":0,"unitCertificationFee":2.3,"currency":"CNY"}
        """);
    version.setDrawingBomJson("""
        {"sourceVersionId":9999,"nodes":[
        {"itemKey":"root","materialNo":"P001","name":"阀体","quantityPerParent":1,"unit":"只"},
        {"itemKey":"child","parentItemKey":"root","materialNo":"C001","name":"铜管","drawingNo":"D01","specification":"6×0.5",
         "quantityPerParent":2,"unit":"只","sourceWeight":5,"sourceWeightUnit":"g","sourceMaterial":"铜","sourceRemark":"试制"}]}
        """);
    version.setManufacturingJson("""
        {"items":[{"parentMaterialNo":"M001","rawMaterialNo":"R001","netLengthMm":18.5,"grossWeightKg":0.004,"quantityPerParent":0.002,"unit":"kg"}]}
        """);
    version.setPackagingJson("""
        {"referenceMaterialNo":"PK-REF","parentMaterialNo":"PK001","parentQuantity":0.5,"parentQuantityUnit":"组件/件产品","entryMode":"REFERENCE"}
        """);
    version.setSolderItemsJson("""
        {"entryMode":"REFERENCE","reference":{"materialNo":"SOLDER-REF"},"items":[{"materialNo":"S001","quantityPerProduct":0.000100,"unit":"kg"}]}
        """);
    version.setNetLossJson("""
        {"rate":0.02345,"entryMode":"MANUAL"}
        """);
    version.setPriceItemsJson("""
        {"items":[{"materialNo":"R001","organizationCode":"ORG1","currency":"CNY","unit":"kg","entryMode":"FIXED","unitPrice":0.000012300},
        {"materialNo":"C001","organizationCode":"ORG1","currency":"CNY","unit":"只","entryMode":"MANUAL","formula":"铜价*毛重+加工费",
        "parameters":{"blankWeight":1.23456789,"netWeight":1.1,"weightUnit":"克","processFee":0,"agentFee":0.002,"feeUnit":"元/只"},"notes":"小批量"}]}
        """);
    var packaging = new QuoteTechPackageItem();
    packaging.setLineNo(1); packaging.setComponentMaterialNo("BOX001"); packaging.setComponentName("纸箱"); packaging.setComponentSpec("20×30");
    packaging.setQuantity(new BigDecimal("2.000")); packaging.setOriginalUnit("张");
    packaging.setSourceSnapshotJson("{\"kind\":\"REFERENCE\",\"model\":\"BOX-M\"}");
    var auxiliary = new QuoteTechAuxItem();
    auxiliary.setLineNo(1); auxiliary.setAuxiliaryName("清洗剂"); auxiliary.setSubjectCode("6601"); auxiliary.setSubjectName("清洗剂");
    auxiliary.setPricingMethod("CMS_AMOUNT"); auxiliary.setAmount(new BigDecimal("0.280000"));
    auxiliary.setSourceSnapshotJson("{\"cms\":{\"materialNo\":\"AUX-REF\",\"item\":{\"sourceAmount\":9.99}}}");
    List<QuoteTechSalaryItem> salaries = List.of(salaryItem("DIRECT", "1.25000", 1), salaryItem("INDIRECT", "0.30000", 2));
    var modules = TechnicalDataModuleType.orderedCodes().stream().map(type -> new TechnicalDataVersionContentCodec.ModuleSnapshot(
        type, true, "SUPPLEMENTAL", "READY", "SOURCE", "9999", "VERSION", "fingerprint", null, "VALID", "已校验")).toList();
    var submission = new QuoteTechSubmission();
    submission.setContentSchemaVersion(2); submission.setModuleTypesJson(json.writeValueAsString(TechnicalDataModuleType.orderedCodes()));
    submission.setContentSnapshotJson(codec.versionContentJson(version, modules, List.of(packaging), List.of(auxiliary), salaries));
    return submission;
  }

  private QuoteTechSalaryItem salaryItem(String type, String amount, int line) {
    var item = new QuoteTechSalaryItem(); item.setLineNo(line); item.setLaborType(type); item.setAmount(new BigDecimal(amount));
    item.setSourceSnapshotJson("{\"reference\":{\"materialNo\":\"SAL-REF\",\"direct\":{\"amountYuan\":900.99},\"indirect\":{\"amountYuan\":900.99}}}");
    return item;
  }
}
