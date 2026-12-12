package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.QuoteTechSubmission;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 将本人本次提交的冻结内容转成 OA 单字段说明；不读取当前草稿，不查询或发送 OA。 */
@Component
public class TechnicalDataSubmissionRemark {
  private static final Logger log = LoggerFactory.getLogger(TechnicalDataSubmissionRemark.class);
  private final ObjectMapper json;

  public TechnicalDataSubmissionRemark(ObjectMapper json) {
    this.json = json.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
  }

  /** productLabel 由调用方从提交关联的产品取得（料号；无料号时用明确的型号/明细行标识）。 */
  public String generate(String productLabel, QuoteTechSubmission submission) {
    return generate(productLabel, submission, false);
  }

  /** OA 意见长度不足以容纳全部明细时，保留本次实际值的概要；完整冻结明细由地址查看。 */
  public String generateBrief(String productLabel, QuoteTechSubmission submission) {
    return generate(productLabel, submission, true);
  }

  static String productLabel(QuoteTechProduct product) {
    if (product.getMaterialNo() != null && !product.getMaterialNo().isBlank()) {
      return product.getMaterialNo();
    }
    if (product.getSourceModel() != null && !product.getSourceModel().isBlank()) {
      return "型号：" + product.getSourceModel().strip();
    }
    if (product.getSourceSpec() != null && !product.getSourceSpec().isBlank()) {
      return "规格：" + product.getSourceSpec().strip();
    }
    throw new IllegalArgumentException("产品行 " + product.getOaFormItemId() + " 的料号、型号、规格至少填写一项");
  }

  public record SubmittedProduct(String productLabel, QuoteTechSubmission submission) {
    public SubmittedProduct(QuoteTechProduct product, QuoteTechSubmission submission) {
      this(submitLabel(product), submission);
    }

    private static String submitLabel(QuoteTechProduct product) {
      try {
        return TechnicalDataSubmissionRemark.productLabel(product);
      } catch (IllegalArgumentException missingLabel) {
        return "明细行" + product.getOaFormItemId();
      }
    }
  }

  /** 多产品整单共用一个 OA 意见字段；摘要从冻结内容生成，完整明细保留在工作台。 */
  public String generateDocument(List<SubmittedProduct> products) {
    if (products == null || products.isEmpty()) throw invalid("本次没有提交产品");
    try {
      return formatDocument(products);
    } catch (RuntimeException failure) {
      // 调用方已校验并冻结补录资料。OA 意见格式异常时，完整资料仍可在原待办查看。
      log.warn("I03 补录说明生成失败，改用简短说明，产品数={}，异常类型={}",
          products.size(), failure.getClass().getSimpleName());
      return "本次提交" + products.size() + "个产品的补录资料。完整资料见补录工作台。";
    }
  }

  private String formatDocument(List<SubmittedProduct> products) {
    var full = products.stream().map(row -> generate(row.productLabel(), row.submission())).toList();
    String text = String.join("\n", full);
    if (fitsOa(text)) return text;
    text = String.join("\n", products.stream().map(row -> generateBrief(row.productLabel(), row.submission())).toList());
    if (fitsOa(text)) return text;
    var modules = new java.util.EnumMap<TechnicalDataModuleType, Integer>(TechnicalDataModuleType.class);
    int ownPrices = 0, sharedPrices = 0;
    for (var product : products) {
      var snapshot = read(product.submission().getContentSnapshotJson());
      for (var value : read(product.submission().getModuleTypesJson())) {
        var type = TechnicalDataModuleType.valueOf(value.asText()); modules.merge(type, 1, Integer::sum);
        if (type == TechnicalDataModuleType.PRICE) {
          ownPrices += rows(object(object(snapshot, "supplements"), "prices"), "items").size();
          sharedPrices += sharedPrices(object(snapshot, "details")).size();
        }
      }
    }
    var parts = new ArrayList<String>();
    for (var module : modules.entrySet()) {
      String label = switch (module.getKey()) {
        case DRAWING_BOM -> "图库";
        case MANUFACTURING -> "制造件";
        default -> module.getKey().displayName();
      };
      parts.add(label + module.getValue() + "个产品" + (module.getKey() == TechnicalDataModuleType.PRICE
          ? "（自填" + ownPrices + "项、引用" + sharedPrices + "项）" : ""));
    }
    text = "本次提交" + products.size() + "个产品：" + String.join("、", parts) + "。完整明细见补录工作台。";
    if (products.size() == 1) {
      String labeled = "产品" + compact(products.getFirst().productLabel()) + "：" + text;
      if (fitsOa(labeled)) text = labeled;
    }
    com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowClient.validateRemark(text);
    return text;
  }

  private static boolean fitsOa(String text) { return text.codePointCount(0, text.length()) <= 200; }

  private String generate(String productLabel, QuoteTechSubmission submission, boolean brief) {
    if (productLabel == null || productLabel.isBlank() || submission == null
        || !Integer.valueOf(2).equals(submission.getContentSchemaVersion())) {
      throw invalid("需要产品标识和九模块提交记录");
    }
    JsonNode snapshot = read(submission.getContentSnapshotJson());
    if (snapshot.path("schemaVersion").asInt() != 2) throw invalid("提交快照版本不是 2");
    JsonNode details = object(snapshot, "details");
    JsonNode supplements = object(snapshot, "supplements");
    EnumSet<TechnicalDataModuleType> scope = EnumSet.noneOf(TechnicalDataModuleType.class);
    JsonNode types = read(submission.getModuleTypesJson());
    if (!types.isArray() || types.isEmpty()) throw invalid("本次提交模块为空");
    for (JsonNode type : types) {
      try {
        if (!type.isTextual() || !scope.add(TechnicalDataModuleType.valueOf(type.asText()))) {
          throw invalid("本次提交模块重复或格式错误");
        }
      } catch (IllegalArgumentException exception) {
        throw invalid("本次提交包含未知、重复或无效模块");
      }
    }
    var recorded = EnumSet.noneOf(TechnicalDataModuleType.class);
    for (JsonNode module : rows(details, "modules")) {
      if (module.path("required").asBoolean()) {
        try { recorded.add(TechnicalDataModuleType.valueOf(module.path("moduleType").asText())); }
        catch (IllegalArgumentException exception) { throw invalid("快照包含未知模块"); }
      }
    }
    if (!recorded.containsAll(scope)) throw invalid("本次提交模块与冻结快照不一致");

    List<String> sections = new ArrayList<>();
    for (TechnicalDataModuleType type : scope) {
      String value = coveredByBom(type, details) ? "随完整BOM提供" : brief ? brief(type, details, supplements) : switch (type) {
        case PROFILE -> profile(details, supplements);
        case DRAWING_BOM -> supplements.hasNonNull("technicalBom") ? completeBom(object(supplements,"technicalBom"),false)
            : drawing(object(supplements, "drawingBom"));
        case MANUFACTURING -> manufacturing(object(supplements, "manufacturing"), false);
        case PACKAGE -> packaging(details, object(supplements, "packaging"));
        case AUXILIARY -> auxiliary(details);
        case SOLDER -> solder(object(supplements, "solder"), false);
        case SALARY -> salary(details);
        case NET_LOSS -> netLoss(object(supplements, "netLoss"));
        case PRICE -> prices(details, object(supplements, "prices"));
      };
      if (value.isBlank()) throw invalid(type.displayName() + "缺少实际内容");
      String label = type == TechnicalDataModuleType.DRAWING_BOM
          ? supplements.hasNonNull("technicalBom") ? "BOM补录" : brief ? "图库" : type.displayName() : type.displayName();
      sections.add(label + "[" + value + "]");
    }
    // 意见只写能识别本次变更的摘要；完整字段和来源保存在冻结快照，通过工作台链接查看。
    // 超出 OA 已知长度时由调用方明确拒绝，不能截断已生成的意见。
    return "产品" + compact(productLabel) + "：" + String.join("；", sections) + "。";
  }

  private String brief(TechnicalDataModuleType type, JsonNode details, JsonNode supplements) {
    return switch (type) {
      case PROFILE -> {
        var fees = optionalFees(supplements);
        if (requestedProductFees(supplements)) yield unitFees(fees);
        yield "属性" + requiredText(details, "productProperty") + "，工装" + optionalFee(fees, "unitToolingFee") + "/模具" + optionalFee(fees, "unitMouldFee")
            + "/认证" + optionalFee(fees, "unitCertificationFee")
            + (fees.hasNonNull("unitDepreciationFee") ? "/折旧" + optionalFee(fees, "unitDepreciationFee") : "") + "元/件" + plateMaterial(supplements);
      }
      case DRAWING_BOM -> {
        if(supplements.hasNonNull("technicalBom")) yield completeBom(object(supplements,"technicalBom"),true);
        var drawing = object(supplements, "drawingBom");
        var nodes = rows(drawing, "nodes");
        if (nodes.isEmpty()) throw invalid("图库没有实际明细");
        String drawingNo = text(drawing.path("evidence"), "drawingNo");
        yield (drawingNo.isEmpty() ? "" : "图号" + drawingNo + "，") + nodes.size() + "项明细";
      }
      case MANUFACTURING -> manufacturing(object(supplements, "manufacturing"), true);
      case PACKAGE -> {
        var packageContent = object(supplements, "packaging");
        if (TechnicalDataPackageRules.DIRECT_AMOUNT.equals(text(packageContent, "entryMode"))) {
          yield directPackageAmount(packageContent);
        }
        yield (TechnicalDataPackageRules.QUANTITY_BASIS.equals(text(packageContent, "quantityBasis"))
            ? "母件底数" + number(packageContent, "parentBaseQuantity")
            : "母件" + requiredText(packageContent, "parentMaterialNo") + "×" + number(packageContent, "parentQuantity")) + "，子件"
            + rows(details, "packageItems").size() + "项";
      }
      case AUXILIARY -> {
        var items = rows(details, "auxiliaryItems");
        if (items.isEmpty()) throw invalid("辅料没有实际明细");
        BigDecimal total = BigDecimal.ZERO;
        for (JsonNode item : items) total = total.add(decimal(item, "amount"));
        yield items.size() == 1
            ? requiredText(items.get(0), "auxiliaryName") + number(items.get(0), "amount") + "元/只"
            : items.size() + "项合计" + total.stripTrailingZeros().toPlainString() + "元/只";
      }
      case SOLDER -> solder(object(supplements, "solder"), true);
      case SALARY -> briefSalary(details);
      case NET_LOSS -> decimal(object(supplements, "netLoss"), "rate")
          .movePointRight(2).stripTrailingZeros().toPlainString() + "%";
      case PRICE -> {
        var items = rows(object(supplements, "prices"), "items");
        var shared = sharedPrices(details);
        if (!shared.isEmpty()) yield items.isEmpty() ? "引用" + shared.size() + "项已有价格"
            : "自填" + items.size() + "项，引用" + shared.size() + "项已有价格";
        if (items.isEmpty()) throw invalid("价格没有实际明细");
        var first = items.get(0);
        yield items.size() == 1 && "FIXED".equals(requiredText(first, "entryMode"))
            ? priceLabel(first) + "不含税" + number(first, "unitPrice")
                + currency(first) + "/" + requiredText(first, "unit")
            : items.size() + "项价格，首项" + priceLabel(first);
      }
    };
  }

  private String briefSalary(JsonNode details) {
    JsonNode salaries = rows(details, "salaryItems");
    if (salaries.isEmpty()) throw invalid("工资没有实际明细");
    List<String> amounts = new ArrayList<>();
    for (JsonNode row : salaries) {
      String label = switch (requiredText(row, "laborType")) {
        case "DIRECT" -> "直接";
        case "INDIRECT" -> "辅助";
        default -> throw invalid("未知工资类型");
      };
      amounts.add(label + number(row, "amount"));
    }
    // 多板块时意见保留实际金额；参考来源仍在冻结详情中，避免重复说明挤占 OA 字段。
    return String.join("/", amounts) + "元/只";
  }

  private boolean requestedProductFees(JsonNode supplements) {
    for (var fact : supplements.path("sources").path("modules")) {
      if ("PROFILE".equals(text(fact, "moduleType"))
          && TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(text(fact, "reasonCode"))) return true;
    }
    return false;
  }

  private String profile(JsonNode details, JsonNode supplements) {
    String fees = unitFees(optionalFees(supplements));
    if (requestedProductFees(supplements)) return fees;
    return "属性" + requiredText(details, "productProperty") + "，" + fees + plateMaterial(supplements);
  }

  private String unitFees(JsonNode fees) {
    List<String> fields = new ArrayList<>();
    String unit = (fees.isNull() || fees.isMissingNode() ? "元" : currency(fees)) + "/件";
    fields.add("工装" + optionalFee(fees, "unitToolingFee") + unit);
    fields.add("模具" + optionalFee(fees, "unitMouldFee") + unit);
    fields.add("认证" + optionalFee(fees, "unitCertificationFee") + unit);
    fields.add("折旧" + optionalFee(fees, "unitDepreciationFee") + unit);
    return join(fields);
  }

  private String plateMaterial(JsonNode supplements) {
    String material = text(supplements.path("plateMaterial"), "material");
    return material.isEmpty() ? "" : "，板片材质" + material;
  }

  private boolean coveredByBom(TechnicalDataModuleType type, JsonNode details) {
    if(!TechnicalBomModuleCoverage.TYPES.contains(type.name())) return false;
    for(var module:rows(details,"modules")) {
      if(type.name().equals(text(module,"moduleType")) && TechnicalBomModuleCoverage.SOURCE.equals(text(module,"referenceSourceType"))) {
        var evidence=read(requiredText(module,"referenceSnapshotJson"));
        if(evidence.path("productId").asLong()<=0 || !requiredText(module,"referenceFingerprint").equals(requiredText(evidence,"bomFingerprint")))
          throw invalid("完整BOM引用依据不一致");
        return true;
      }
    }
    return false;
  }

  private String completeBom(JsonNode content, boolean brief) {
    var nodes=rows(content,"nodes");
    if(nodes.isEmpty()) throw invalid("完整BOM没有实际明细");
    String source=switch(requiredText(content,"entryMode")) {
      case "REFERENCE" -> "参考成品"+requiredText(object(content,"reference"),"productCode");
      case "UPLOAD" -> "上传"+requiredText(object(content,"upload"),"fileName");
      default -> throw invalid("未知完整BOM填写方式");
    };
    if(brief) return source+"，"+nodes.size()+"项明细";
    var values=new ArrayList<String>();
    for(var node:nodes) {
      var row=object(node,"input");
      String code=text(node,"resolvedMaterialCode");
      if(code.isEmpty()) code=text(row,"materialCode");
      if(code.isEmpty()) code=text(row,"specification");
      if(code.isEmpty()) code=requiredText(row,"model");
      values.add(requiredText(row,"hierarchy")+" "+code+"×"+bomQuantity(row)+requiredText(row,"unit")+"/母件");
    }
    return source+"，"+items(values);
  }

  // The complete-BOM DTO serializes precise quantities as decimal strings.
  private String bomQuantity(JsonNode row) {
    var value=row.path("quantity");
    if(!value.isTextual() && !value.isNumber()) throw invalid("BOM用量缺失或格式错误");
    try { return new BigDecimal(value.asText()).stripTrailingZeros().toPlainString(); }
    catch(NumberFormatException exception) { throw invalid("BOM用量缺失或格式错误"); }
  }

  private String priceLabel(JsonNode row) {
    String code=text(row,"materialNo");
    return code.isEmpty()?"规格"+requiredText(row,"specification"):code;
  }

  private String drawing(JsonNode content) {
    JsonNode nodes = rows(content, "nodes");
    Map<String, String> names = new HashMap<>();
    for (JsonNode node : nodes) names.put(requiredText(node, "itemKey"), itemName(node));
    List<String> items = new ArrayList<>();
    for (JsonNode node : nodes) {
      List<String> fields = new ArrayList<>();
      String parent = text(node, "parentItemKey");
      if (!parent.isEmpty() && !names.containsKey(parent)) throw invalid("图库明细父项缺失");
      fields.add((parent.isEmpty() ? "" : names.get(parent) + "→") + itemName(node));
      addText(fields, node, "drawingNo", "图号");
      addText(fields, node, "specification", "规格");
      // 当前图库快照没有数量单位，保留数量本身，不能把它擅自解释为重量或件数。
      fields.add("数量" + number(node, "quantityPerParent") + text(node, "unit") + "/母件");
      addNumber(fields, node, "sourceWeight", "重量", text(node, "sourceWeightUnit"));
      addText(fields, node, "sourceMaterial", "材质");
      addText(fields, node, "sourceRemark", "备注");
      items.add(join(fields));
    }
    return items(items);
  }

  private String manufacturing(JsonNode content, boolean brief) {
    List<String> items = new ArrayList<>();
    var raw = rows(content, "items");
    int supplies = content.hasNonNull("supplies") ? rows(content, "supplies").size() : 0;
    if (brief) {
      if (!raw.isEmpty()) items.add(raw.size() + "项原料");
      if (supplies > 0) items.add(supplies + "项供货确认");
      if (items.isEmpty()) throw invalid("本次没有实际明细");
      return join(items);
    }
    for (JsonNode row : raw) {
      List<String> fields = new ArrayList<>();
      fields.add(requiredText(row, "parentMaterialNo") + "→" + requiredText(row, "rawMaterialNo"));
      addNumber(fields, row, "netLengthMm", "净长", "mm");
      addNumber(fields, row, "grossWeightKg", "毛重", "kg");
      fields.add("用量" + number(row, "quantityPerParent") + requiredText(row, "unit") + "/制造件");
      items.add(join(fields));
    }
    if (supplies > 0) items.add(supplies + "项供货确认");
    return items(items);
  }

  private String packaging(JsonNode details, JsonNode content) {
    if (TechnicalDataPackageRules.DIRECT_AMOUNT.equals(text(content, "entryMode"))) return directPackageAmount(content);
    List<String> fields = new ArrayList<>();
    addText(fields, content, "referenceMaterialNo", "参考");
    fields.add(packageQuantityDescription(content));
    for (JsonNode row : rows(details, "packageItems")) {
      String code = text(row, "componentMaterialNo");
      String name = text(row, "componentName");
      JsonNode evidence = evidence(row);
      String identity = name + code;
      if (code.isEmpty()) {
        String model = text(evidence, "model");
        String spec = text(row, "componentSpec");
        if (!model.isEmpty()) identity += "/" + model;
        if (!spec.isEmpty() && !spec.equals(model)) identity += "/" + spec;
      }
      if (identity.isEmpty()) throw invalid("包装子件缺少名称、料号或型号");
      fields.add(identity + "×" + number(row, "quantity") + requiredText(row, "originalUnit") + "/组件");
    }
    return join(fields);
  }

  private String directPackageAmount(JsonNode content) {
    return "直接填写包装费用" + number(content, "directAmount") + "元/件";
  }

  private String packageQuantityDescription(JsonNode content) {
    String parent = text(content, "parentMaterialNo");
    if (TechnicalDataPackageRules.QUANTITY_BASIS.equals(text(content, "quantityBasis"))) {
      return (parent.isEmpty() ? "" : "母件" + parent + "，") + "母件底数" + number(content, "parentBaseQuantity") + "件产品";
    }
    return "母件" + parent + "×" + number(content, "parentQuantity") + "/产品";
  }

  private String auxiliary(JsonNode details) {
    List<String> items = new ArrayList<>();
    for (JsonNode row : rows(details, "auxiliaryItems")) {
      List<String> fields = new ArrayList<>();
      addText(fields, row, "auxiliaryMaterialNo", "");
      addText(fields, row, "auxiliaryName", "");
      addText(fields, row, "subjectCode", "科目");
      if (!text(row, "subjectName").equals(text(row, "auxiliaryName"))) addText(fields, row, "subjectName", "");
      fields.add(number(row, "amount") + "元/只");
      JsonNode source = evidence(row);
      addText(fields, source.path("cms"), "materialNo", "参考料号");
      JsonNode uploaded = source.path("upload").path("item");
      addText(fields, uploaded, "partName", "部件");
      addText(fields, uploaded, "processName", "工序");
      addText(fields, row, "remark", "备注");
      items.add(join(fields));
    }
    return items(items);
  }

  private String solder(JsonNode content, boolean brief) {
    var items = rows(content, "items");
    if (TechnicalDataSolderRules.NONE.equals(text(content, "entryMode"))) {
      if (!items.isEmpty() || content.hasNonNull("reference")) {
        throw invalid("不需要焊料时不能填写焊料明细或参考成品");
      }
      return "不需要焊料，0元";
    }
    if (items.isEmpty()) throw invalid("焊料没有实际明细");
    if (brief) {
      var first = items.get(0);
      return items.size() == 1 ? requiredText(first, "materialNo") + "×"
          + number(first, "quantityPerProduct") + requiredText(first, "unit") + "/件"
          : items.size() + "项焊料";
    }
    List<String> fields = new ArrayList<>();
    addText(fields, content.path("reference"), "materialNo", "参考料号");
    for (JsonNode row : items) {
      fields.add(requiredText(row, "materialNo") + "用量" + number(row, "quantityPerProduct")
          + requiredText(row, "unit") + "/产品");
    }
    return join(fields);
  }

  private String salary(JsonNode details) {
    JsonNode rows = rows(details, "salaryItems");
    List<String> references = new ArrayList<>();
    for (JsonNode row : rows) references.add(text(evidence(row).path("reference"), "materialNo"));
    String sharedReference = !references.isEmpty() && !references.getFirst().isEmpty()
        && references.stream().distinct().count() == 1 ? references.getFirst() : "";
    List<String> items = new ArrayList<>();
    for (int index = 0; index < rows.size(); index++) {
      JsonNode row = rows.get(index);
      String name = switch (requiredText(row, "laborType")) {
        case "DIRECT" -> "直接人工";
        case "INDIRECT" -> "辅助人工";
        default -> throw invalid("未知工资类型");
      };
      String item = name + number(row, "amount") + "元/只";
      String reference = references.get(index);
      if (sharedReference.isEmpty() && !reference.isEmpty()) item += "(参考料号" + reference + ")";
      items.add(item);
    }
    return (sharedReference.isEmpty() ? "" : "参考料号" + sharedReference + "，") + join(items);
  }

  private String netLoss(JsonNode content) {
    List<String> fields = new ArrayList<>();
    fields.add(decimal(content, "rate").movePointRight(2).stripTrailingZeros().toPlainString() + "%");
    addText(fields, content.path("reference").path("source"), "materialNo", "参考料号");
    return join(fields);
  }

  private String prices(JsonNode details, JsonNode content) {
    List<String> items = new ArrayList<>();
    for (JsonNode row : rows(content, "items")) {
      List<String> fields = new ArrayList<>();
      fields.add(priceLabel(row));
      addText(fields, row, "organizationCode", "组织");
      String unit = currency(row) + "/" + requiredText(row, "unit");
      String mode = requiredText(row, "entryMode");
      if ("FIXED".equals(mode)) {
        fields.add("不含税单价" + number(row, "unitPrice") + unit);
      } else if ("REFERENCE".equals(mode) || "MANUAL".equals(mode)) {
        fields.add("不含税公式(" + unit + ")=" + requiredText(row, "formula"));
        addText(fields, row, "referenceMaterialNo", "参考料号");
        if (row.hasNonNull("parameters")) {
          JsonNode parameters = object(row, "parameters");
          addNumber(fields, parameters, "blankWeight", "下料重", text(parameters, "weightUnit"));
          addNumber(fields, parameters, "netWeight", "净重", text(parameters, "weightUnit"));
          addNumber(fields, parameters, "processFee", "加工费", text(parameters, "feeUnit"));
          addNumber(fields, parameters, "agentFee", "代理费", text(parameters, "feeUnit"));
        }
      } else throw invalid("未知价格填写方式");
      addText(fields, row, "notes", "备注");
      items.add(join(fields));
    }
    var shared = sharedPrices(details);
    if (!shared.isEmpty()) items.add("引用已有补录价格：" + String.join("、", shared));
    if (items.isEmpty()) throw invalid("价格没有实际明细");
    return items(items);
  }

  /** 只读本次冻结的共享依据，既不重查当前草稿，也不复制或发布第二份价格。 */
  private List<String> sharedPrices(JsonNode details) {
    var result = new ArrayList<String>();
    var identities = new java.util.HashSet<String>();
    for (var module : rows(details, "modules")) {
      if (!"PRICE".equals(text(module, "moduleType")) || !"TECH_PRICE_SHARED".equals(text(module, "referenceSourceType"))) continue;
      var reference = read(requiredText(module, "referenceSnapshotJson"));
      var requirements = object(reference, "requirements");
      if (!requirements.path("issues").isArray() || !requirements.path("issues").isEmpty()) throw invalid("共享价格尚未通过检查");
      var owners = rows(reference, "owners");
      var items = rows(requirements, "items");
      if (items.isEmpty()) throw invalid("共享价格没有实际引用");
      for (var item : items) {
        String code = priceLabel(item);
        String identity = text(item,"materialNo").isEmpty() ? requiredText(item,"itemKey") : requiredText(item,"materialNo");
        if (!"SHARED".equals(text(item, "status"))) throw invalid("共享价格尚未填完整：" + code);
        boolean owned = false;
        for (var owner : owners) {
          if (identity.equals(text(owner, text(item,"materialNo").isEmpty()?"itemKey":"materialNo")) && owner.path("productId").asLong() > 0 && owner.path("versionId").asLong() > 0
              && requiredText(item, "organizationCode").equals(text(owner, "organizationCode"))
              && requiredText(item, "unit").equals(text(owner, "unit")) && requiredText(item, "currency").equals(text(owner, "currency"))) owned = true;
        }
        if (!owned || !identities.add(identity)) throw invalid("共享价格来源缺失或重复：" + code);
        result.add(code);
      }
    }
    return List.copyOf(result);
  }

  private JsonNode evidence(JsonNode item) {
    String value = text(item, "sourceSnapshotJson");
    return value.isEmpty() ? json.createObjectNode() : read(value);
  }

  private JsonNode read(String value) {
    if (value == null || value.isBlank()) throw invalid("提交快照为空");
    try {
      JsonNode result = json.readTree(value);
      if (result == null || result.isNull()) throw invalid("提交快照为空");
      return result;
    } catch (JsonProcessingException exception) {
      throw invalid("提交快照无法解析");
    }
  }

  private static JsonNode object(JsonNode parent, String field) {
    JsonNode value = parent.path(field);
    if (!value.isObject()) throw invalid(field + "内容缺失");
    return value;
  }

  private static JsonNode rows(JsonNode parent, String field) {
    JsonNode value = parent.path(field);
    if (!value.isArray()) throw invalid(field + "明细缺失");
    for (JsonNode row : value) if (!row.isObject()) throw invalid(field + "明细格式错误");
    return value;
  }

  private static String itemName(JsonNode row) {
    List<String> fields = new ArrayList<>();
    addText(fields, row, "materialNo", "");
    addText(fields, row, "name", "");
    if (fields.isEmpty()) throw invalid("明细缺少料号和名称");
    return String.join("/", fields);
  }

  private static void addText(List<String> fields, JsonNode row, String key, String label) {
    String value = text(row, key);
    if (!value.isEmpty()) fields.add(label + value);
  }

  private static void addNumber(List<String> fields, JsonNode row, String key, String label, String unit) {
    if (row.hasNonNull(key)) fields.add(label + number(row, key) + unit);
  }

  private static String text(JsonNode row, String key) {
    JsonNode value = row.path(key);
    if (value.isMissingNode() || value.isNull()) return "";
    if (!value.isTextual()) throw invalid(key + "应为文本");
    return compact(value.asText());
  }

  private static String requiredText(JsonNode row, String key) {
    String value = text(row, key);
    if (value.isEmpty()) throw invalid(key + "缺失");
    return value;
  }

  private static BigDecimal decimal(JsonNode row, String field) {
    JsonNode value = row.path(field);
    if (!value.isNumber()) throw invalid(field + "数值缺失或格式错误");
    return value.decimalValue();
  }

  private static String number(JsonNode row, String field) {
    return decimal(row, field).stripTrailingZeros().toPlainString();
  }

  private static JsonNode optionalFees(JsonNode supplements) {
    var fees = supplements.path("productFees");
    if (!fees.isNull() && !fees.isMissingNode() && !fees.isObject()) throw invalid("产品费用格式错误");
    return fees;
  }

  private static String optionalFee(JsonNode fees, String field) {
    JsonNode value = fees.path(field);
    if (value.isMissingNode() || value.isNull()) return "未填";
    if (fees.path("encodingVersion").asInt(1) == 2 && value.isTextual()) {
      var amount = com.sanhua.marketingcost.service.costing.ProductFeeContract.parseAmount(value.textValue());
      if (amount == null) throw invalid(field + "数值缺失或格式错误");
      return amount.toPlainString();
    }
    return number(fees, field);
  }

  private static String currency(JsonNode row) {
    String value = requiredText(row, "currency");
    return "CNY".equals(value) ? "元" : value;
  }

  private static String compact(String value) { return value.replaceAll("[\\p{Cntrl}\\s]+", " ").trim(); }
  private static String join(List<String> fields) { return String.join("，", fields); }
  private static String items(List<String> items) { return items.isEmpty() ? "无明细" : String.join("；", items); }
  private static IllegalArgumentException invalid(String message) {
    return new IllegalArgumentException("无法生成补录说明：" + message);
  }
}
