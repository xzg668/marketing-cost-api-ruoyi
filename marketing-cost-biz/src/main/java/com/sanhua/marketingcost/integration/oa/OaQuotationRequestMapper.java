package com.sanhua.marketingcost.integration.oa;

import static com.sanhua.marketingcost.integration.oa.OaQuotationFields.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.dto.ingest.*;
import com.sanhua.marketingcost.service.costing.OaCostingDivision;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import org.springframework.stereotype.Component;

/** OA 原表单字段在此转换为导入共用对象；数据库和核算服务不依赖 OA 的拼音 key。 */
@Component
public class OaQuotationRequestMapper {
  public record SourceLine(String tableKey, String rowId, String externalLineId) {}

  public record Mapped(
      String requestId,
      OaQuoteRequest quote,
      List<SourceLine> lines,
      List<OaQuotationResponse.InputIssue> issues) {}

  private static final String SR_BATCH_FIELDS = "plpmxb";
  private static final String SR_NEW_FIELDS = "xpmxb";
  private final OaMessageCodec codec;

  public OaQuotationRequestMapper(OaMessageCodec codec) {
    this.codec = codec;
  }

  public static String rejectionNode(JsonNode root) {
    String outer = nodeId(root);
    String main = nodeId(root.path("mainData"));
    if (outer != null && main != null && !outer.equals(main)) {
      fail("mainData.rejectNodeid", "需求最外层与主表的退回节点不一致，请核实 OA 需求");
    }
    return outer != null ? outer : main;
  }

  private static String nodeId(JsonNode object) {
    if (!object.hasNonNull("rejectNodeid")) return null;
    String node = text(object, "rejectNodeid", 128);
    if (!node.matches("[A-Za-z0-9._:-]+")) fail("rejectNodeid", "退回节点ID格式不正确");
    return node;
  }

  public Mapped map(JsonNode root, OaPeer peer) {
    object(
        root,
        "$",
        Set.of("requestId", "rejectNodeid", "formNo", "processCode", "mainData", "detailData"));
    String requestId = text(root, "requestId", 128);
    String rejectToNodeId = rejectionNode(root);
    String formNo = text(root, "formNo", 64);
    String process = text(root, "processCode", 20);
    if (!Set.of("FI-SC-005", "FI-SC-006", "FI-SC-020", "FI-SR-005").contains(process))
      fail("processCode", "不支持的表单模板编码");
    JsonNode main = normalizedMainData(root);
    boolean sr = process.equals("FI-SR-005"),
        sc5 = process.equals("FI-SC-005"),
        sc6 = process.equals("FI-SC-006");
    String business = sc5 ? "新品" : value(main, sr ? "ywlx" : sc6 ? "ywlx1" : "ywlx");
    if (sr && !Set.of("批量品", "新品", "衍生品").contains(Objects.toString(business, "")))
      fail("mainData.ywlx", "SR业务类型必须为批量品、新品或衍生品");
    if (!sr && !sc5 && business != null && !Set.of("标准品", "批量品").contains(business))
      fail("mainData." + (sc6 ? "ywlx1" : "ywlx"), "业务类型应为标准品或批量品");
    boolean batch = "批量品".equals(business);
    List<Field> headers =
        sr
            ? concat(SR_MAIN, "新品".equals(business) ? SR_NEW_MAIN : SR_BATCH_MAIN)
            : sc5 ? SC005_MAIN : sc6 ? SC006_MAIN : SC020_MAIN;
    List<Field> details =
        sr ? batch ? SR_BATCH_ITEM : SR_NEW_ITEM : sc5 ? SC005_ITEM : sc6 ? SC006_ITEM : SC020_ITEM;
    validateStorageValues(main, headers, true, sr && batch, process, "mainData");
    String divisionKey = sr ? "sssybdx" : sc5 ? "cpsyb" : "syb";
    var originalMain = main;
    main = mappedFields(originalMain, headers);
    // 仅补核算表头，来源字段及转交使用的多选名单保持原文。
    if (OaCostingDivision.usesFirstSelection(process, value(main, divisionKey))) {
      var first = originalMain.path("sybdx").path(0);
      if (!first.isMissingNode()) {
        String name = OaCostingDivision.selectedName(first.textValue());
        if (name == null) fail("mainData.sybdx[0]", "首个事业部须为非空名称字符串，最多128字");
        ((ObjectNode) main).put(divisionKey, name);
      }
    }
    // FI-SR-005 在现有核算里属于商用的家代商口径，不是 HOUSEHOLD 数据隔离域。
    if (!peer.businessUnits().contains("COMMERCIAL"))
      throw OaIntegrationException.invalid("BUSINESS_UNIT_DENIED", "调用方无当前报价业务单元权限");
    QuoteIngestRequest request = new QuoteIngestRequest();
    request.setSourceType("WEAVER_OA");
    request.setSourceSystem(peer.sourceSystem());
    request.setExternalFormNo(requestId);
    request.setOaNo(formNo);
    // 新推送和修订均属于同一 OA 流程，内部报文与接入流水分别保存各次需求。
    request.setVersion("1");
    request.setHeader(header(main, process, sr, sc5, sc6));
    request.setExtraFields(extras(originalMain, headers, "mainData"));
    request.setExtraFees(fees(main, headers, "mainData"));
    List<OaQuotationResponse.InputIssue> issues = new ArrayList<>();
    if (!OaCostingDivision.domesticWhenMissing(process)) {
      missing(issues, main, divisionKey, "产品事业部", "BUSINESS_DIVISION_UNRESOLVED", null, null);
    }
    missing(issues, main, sr ? "sqrq" : "sqsj", "申请日期", "SOURCE_FIELD_MISSING", null, null);
    if (value(main, "sqbm") == null && value(main, "sqcs") == null)
      missing(issues, main, "sqbm", "申请部门/处室", "SOURCE_FIELD_MISSING", null, null);
    String salesKey = overseasSalesField(main, sr);
    if (sr || sc5 || sc6) {
      yesNo(main, salesKey, "mainData." + salesKey);
      if (sr) missing(issues, main, salesKey, "海外销售方式", "SOURCE_FIELD_MISSING", null, null);
    }
    JsonNode rows = root.path("detailData");
    if (!rows.isArray() || rows.isEmpty() || rows.size() > 1000)
      fail("detailData", "有效产品明细须为1至1000行");
    List<QuoteIngestItemRequest> items = new ArrayList<>();
    List<SourceLine> lines = new ArrayList<>();
    Set<String> identities = new HashSet<>();
    Set<Integer> orders = new HashSet<>();
    // 家代商新品、衍生品共用第二张明细表。仅在对应业务类型内接受 OA 的表名和对象别名。
    String expectedTable = sr && !batch ? "明细表2" : "明细表1";
    String tableAlias = batch ? "批量品明细表" : "新品明细表";
    String fieldsAlias = batch ? SR_BATCH_FIELDS : SR_NEW_FIELDS;
    Set<String> rowKeys = sr
        ? Set.of("tableKey", "rowId", "rowIndex", "fields", fieldsAlias)
        : Set.of("tableKey", "rowId", "rowIndex", "fields");
    for (int i = 0; i < rows.size(); i++) {
      JsonNode row = rows.get(i);
      String path = "detailData[" + i + "]";
      object(row, path, rowKeys);
      String table = text(row, "tableKey", 64), rowId = text(row, "rowId", 128);
      if (!expectedTable.equals(table) && !(sr && tableAlias.equals(table)))
        fail(path + ".tableKey", "当前类型应使用" + expectedTable);
      long ordinal = positive(row.path("rowIndex"), path + ".rowIndex");
      if (ordinal > 1000 || !orders.add((int) ordinal))
        fail(path + ".rowIndex", "行序号须为1至1000且不能重复");
      // 表名别称不改变产品行身份；原表名仍留在来源字段和回执中。
      String externalId = codec.canonicalHash(List.of(expectedTable, rowId));
      if (!identities.add(externalId)) fail(path + ".rowId", "同一明细表的行标识不能重复");
      if (row.hasNonNull("fields") && row.hasNonNull(fieldsAlias)
          && !row.get("fields").equals(row.get(fieldsAlias))) {
        fail(path, "fields与" + fieldsAlias + "内容不一致，无法确定产品明细");
      }
      String fieldsKey = detailFieldsKey(row);
      String fieldsPath = path + "." + fieldsKey;
      JsonNode f = row.path(fieldsKey);
      validateStorageValues(f, details, false, sr && batch, process, fieldsPath);
      f = mappedFields(f, details);
      QuoteIngestItemRequest item = item(f, main, process, business, sr, sc5, sc6, batch);
      item.setExternalLineId(externalId);
      item.setSeq((int) ordinal);
      item.setExtraFields(extras(f, details, fieldsPath));
      item.getExtraFields().add(extra("OA_TABLE_KEY", "原明细表", table, "TEXT", path + ".tableKey"));
      item.getExtraFields().add(extra("OA_ROW_ID", "原明细行", rowId, "TEXT", path + ".rowId"));
      if (item.getAnnualVolume() != null)
        item.getExtraFields()
            .add(
                extra(
                    "ANNUAL_VOLUME_UNIT",
                    "预计年用量单位",
                    "TEN_THOUSAND_PIECES",
                    "TEXT",
                    fieldsPath));
      item.setExtraFees(fees(f, details, fieldsPath));
      if (item.getMaterialNo() == null
          && item.getSunlModel() == null
          && item.getCustomerDrawing() == null)
        issues.add(
            new OaQuotationResponse.InputIssue(
                fieldsPath + ".lh",
                table,
                rowId,
                "PRODUCT_UNRESOLVED",
                "BLOCKER",
                "BUSINESS_SOURCE",
                "料号、型号和客户图号均未提供，需补充产品识别资料"));
      items.add(item);
      lines.add(new SourceLine(table, rowId, externalId));
    }
    items.sort(Comparator.comparing(QuoteIngestItemRequest::getSeq));
    request.setItems(items);
    return new Mapped(
        requestId,
        new OaQuoteRequest(requestId, "COMMERCIAL", request, rejectToNodeId),
        List.copyOf(lines),
        List.copyOf(issues));
  }

  /** 家代商所属事业部可为单个名称或多选数组。接单和修订比较共用同一口径，原文不改。 */
  static JsonNode normalizedMainData(JsonNode root) {
    JsonNode main = root.path("mainData");
    JsonNode divisions = main.path("sssybdx");
    if (!"FI-SR-005".equals(root.path("processCode").asText()) || !divisions.isArray()) return main;

    Set<String> names = new LinkedHashSet<>();
    for (int i = 0; i < divisions.size(); i++) {
      JsonNode name = divisions.get(i);
      if (!name.isTextual() || name.textValue().isBlank()) {
        fail("mainData.sssybdx[" + i + "]", "所属事业部须为非空名称字符串");
      }
      names.add(name.textValue().strip());
    }
    ObjectNode normalized = ((ObjectNode) main).deepCopy();
    return normalized.put("sssybdx", names.isEmpty() ? null : String.join("、", names));
  }

  /** 已校验的原文在接单和修订比较时必须读取同一个明细对象。 */
  static String detailFieldsKey(JsonNode row) {
    if (row.hasNonNull("fields")) return "fields";
    if (row.hasNonNull(SR_NEW_FIELDS)) return SR_NEW_FIELDS;
    return row.hasNonNull(SR_BATCH_FIELDS) ? SR_BATCH_FIELDS : "fields";
  }

  private JsonNode mappedFields(JsonNode source, List<Field> definitions) {
    // 原文独立留存；其他表单的附加字段不能经共用映射分支影响本单核算。
    return ((ObjectNode) source).deepCopy().retain(definitions.stream().map(Field::key).toList());
  }

  private String overseasSalesField(JsonNode main, boolean sr) {
    if (!sr) return "sftghwckfzdkh";
    String original = value(main, "sftghwshxs");
    String intermediate = value(main, "sftghwshxszjzd");
    if (original != null && intermediate != null && !original.equals(intermediate))
      fail("mainData.sftghwshxszjzd", "两个海外销售标识的值不一致，请核对原单");
    return original == null && intermediate != null ? "sftghwshxszjzd" : "sftghwshxs";
  }

  private QuoteIngestHeaderRequest header(
      JsonNode m, String process, boolean sr, boolean sc5, boolean sc6) {
    QuoteIngestHeaderRequest h = new QuoteIngestHeaderRequest();
    h.setProcessCode(process);
    h.setBusinessUnitType("COMMERCIAL");
    h.setExpenseProductCategory(sr ? "家代商代销产品" : "商用直销产品");
    h.setApplyDate(date(value(m, sr ? "sqrq" : "sqsj"), "mainData." + (sr ? "sqrq" : "sqsj")));
    h.setApplicantName(value(m, "sqr"));
    h.setApplicantUnit(value(m, "sqdw"));
    h.setApplicantDept(value(m, "sqbm"));
    h.setApplicantOffice(value(m, "sqcs"));
    h.setSourceCompany(value(m, sc6 ? "ssgs" : "frzz"));
    h.setSourceBusinessDivision(value(m, sr ? "sssybdx" : sc5 ? "cpsyb" : "syb"));
    h.setCustomer(value(m, "khmc"));
    h.setProductAttr(value(m, sc6 ? "cpsx1" : "cpsx"));
    h.setPriceLinkMode(value(m, sr ? "xsjgldqk" : sc5 ? "tjldfs" : "xsjgsfld"));
    String salesMode = value(m, overseasSalesField(m, sr));
    h.setOverseasSalesMode(salesMode == null && (sc5 || sc6) ? "否" : salesMode);
    h.setTradeTerms(value(m, "mytk"));
    h.setExchangeRate(value(m, "hl"));
    h.setCopperPrice(value(m, sr ? "hsstjj" : sc5 ? "djtjg" : "hsstjjhs"));
    h.setZincPrice(value(m, sr ? "hssxjjhs" : sc5 ? "djxjg" : "hssxjj"));
    h.setAluminumPrice(value(m, !sr && !sc5 && !sc6 ? "hssljj" : "hssljjhs"));
    h.setSus304Price(value(m, sc5 ? "hsssus304jjh" : "hsssus304jj0"));
    h.setSus316lPrice(value(m, sc5 ? "hsssus316jjh" : "hsssus316jj0"));
    h.setBoardTender(bool(m, "sfzbxqjzdbhcp"));
    if (sr) {
      h.setSteelPrice(value(m, "hssbxgjjhs"));
      h.setSilverPrice(value(m, "hssyjjhs"));
    }
    h.setBaseShipping(value(m, sr ? "jzhyf" : "hyfhsbz"));
    h.setRemark(value(m, "bz"));
    return h;
  }

  private QuoteIngestItemRequest item(
      JsonNode f,
      JsonNode m,
      String process,
      String business,
      boolean sr,
      boolean sc5,
      boolean sc6,
      boolean batch) {
    boolean sc20 = process.equals("FI-SC-020");
    QuoteIngestItemRequest v = new QuoteIngestItemRequest();
    v.setProductName(value(f, sc20 ? "pm" : "cpmc"));
    v.setMaterialNo(identity(value(f, "lh")));
    v.setSunlModel(identity(value(f, "shxh")));
    v.setSpec(value(f, "gg"));
    v.setBusinessType(business);
    v.setProductAttr(value(f, "cpxz"));
    v.setCustomerDrawing(identity(value(f, sr ? "khmc" : sc6 ? "khbm" : "__absent")));
    if (sc20) v.setCustomerCode(value(f, "khbm"));
    v.setPackageMethod(value(f, "bzfs"));
    v.setShippingFee(value(f, sc20 ? "ysf" : "ysfyz"));
    // FI-SR-005 批量品的三花配套量就是年用量，单位同为万只。
    if (sr && batch) v.setSupportQty(value(f, "yjnylwz"));
    v.setAnnualVolume(sc20 ? scale(value(f, "yjnylz"), -4) : value(f, "yjnylwz"));
    v.setFirstQuoteFlag(bool(m, "sfscbj"));
    v.setTechnicianName(value(m, "jsy"));
    if (sr) v.setOriginCountry(value(m, "qyg"));
    if (sc5) v.setCertificationRequired(bool(m, "sfyrzxq"));
    v.setTotalWithShip(
        value(f, sc5 ? "hyfzcbbhs" : sc20 || sr && !batch ? "hysfzcbbhs" : "zcbbhs"));
    v.setTotalNoShip(
        value(
            f, sc5 ? "zcbbhyf" : sc20 ? "bhysfzcbbhs" : sr ? batch ? "cb1" : "zcbbhs" : "zcb1bhs"));
    v.setMaterialCost(value(f, "zjclf"));
    v.setLaborCost(value(f, sc5 ? "gz" : "zjrgf"));
    v.setManufacturingCost(value(f, "zzfy"));
    v.setManagementCost(value(f, "qyglf"));
    var option = OaCostValidity.fieldFor(process, business);
    // 兼容原接收接口的可选 cbyxq。原单带入值不作为报价员本次确认。
    String validity = value(f, option == null ? "cbyxq" : option.field());
    if (validity != null) {
      String months = validity.replace("个月", "").replace("月", "");
      if (OaCostValidity.MONTHS.stream().noneMatch(month -> month.toString().equals(months))) {
        fail("detailData.fields", "成本有效期须为1、3、6个月");
      }
      v.setValidMonth(months);
    }
    v.setValidDate(date(value(f, "cbsxrq"), "detailData.fields.cbsxrq"));
    if (sc20) {
      v.setSus304WeightG(value(f, "bxgsu304k"));
      v.setSus316WeightG(value(f, "bxgsu316k"));
      v.setCopperWeightG(value(f, "tzk"));
    }
    return v;
  }

  private List<QuoteExtraFieldRequest> extras(JsonNode node, List<Field> definitions, String path) {
    List<QuoteExtraFieldRequest> result = new ArrayList<>();
    for (Field f : definitions) {
      if (node.has(f.key())) {
        JsonNode original = node.path(f.key());
        String sourceValue = original.isContainerNode() ? original.toString() : value(node, f.key());
        // 展示列最多 2000 字；更长的附加信息完整保留在原报文，不截断、不阻止接收。
        if (sourceValue != null && sourceValue.length() > 2000) continue;
        result.add(
            extra(
                f.key(),
                f.label(),
                sourceValue,
                f.number() ? "NUMBER" : original.isContainerNode() ? "JSON" : "TEXT",
                path + "." + f.key()));
      }
    }
    return result;
  }

  private QuoteExtraFieldRequest extra(
      String key, String label, String value, String type, String path) {
    QuoteExtraFieldRequest f = new QuoteExtraFieldRequest();
    f.setFieldCode(key);
    f.setFieldName(label);
    f.setFieldValue(value);
    f.setValueType(type);
    f.setSourceFieldName(label);
    f.setSourceFieldPath(path);
    return f;
  }

  private List<QuoteExtraFeeRequest> fees(JsonNode node, List<Field> definitions, String path) {
    List<QuoteExtraFeeRequest> out = new ArrayList<>();
    for (Field f : definitions) {
      if (!f.number() || value(node, f.key()) == null) continue;
      String label = f.label();
      String category =
          label.contains("认证费")
              ? "CERTIFICATION"
              : label.contains("设备费")
                  ? "EQUIPMENT"
                  : label.contains("刀具")
                      ? "CUTTER"
                      : label.contains("模具") ? "MOLD" : label.contains("工装") ? "TOOLING" : null;
      if (category == null) continue;
      QuoteExtraFeeRequest fee = new QuoteExtraFeeRequest();
      fee.setFeeCode(f.key());
      fee.setFeeName(label);
      fee.setFeeCategory(category);
      fee.setAmount(value(node, f.key()));
      fee.setUnit(
          label.contains("万元")
              ? "万元"
              : label.contains("元/只") ? "元/只" : label.contains("元") ? "元" : null);
      fee.setRemark("OA原值；税口径和分摊范围以原表单为准");
      fee.setSourceFieldName(label);
      fee.setSourceFieldPath(path + "." + f.key());
      out.add(fee);
    }
    return out;
  }

  /** 原文虽有独立留存，标准列也不能静默截断或四舍五入后进入核算。 */
  private static void validateStorageValues(
      JsonNode node, List<Field> definitions, boolean header, boolean srBatch, String process,
      String path) {
    if (!node.isObject()) fail(path, "须为JSON对象");
    Set<String> definedFields = definitions.stream().map(Field::key)
        .collect(java.util.stream.Collectors.toSet());
    Set<String> numericFields = definitions.stream().filter(Field::number).map(Field::key)
        .collect(java.util.stream.Collectors.toSet());
    Set<String> prices =
        Set.of(
            "djtjg",
            "djxjg",
            "hsstjjhs",
            "hsstjj",
            "hssxjj",
            "hssxjjhs",
            "hssljj",
            "hssljjhs",
            "hsssus304jjh",
            "hsssus316jjh",
            "hsssus304jj0",
            "hsssus316jj0",
            "hssbxgjjhs",
            "hssyjjhs",
            "hyfhsbz",
            "jzhyf");
    Set<String> costs =
        Set.of(
            "ysfyz",
            "ysf",
            "hyfzcbbhs",
            "hysfzcbbhs",
            "zcbbhs",
            "zcbbhyf",
            "bhysfzcbbhs",
            "cb1",
            "zcb1bhs",
            "zjclf",
            "gz",
            "zjrgf",
            "zzfy",
            "qyglf");
    node.fields()
        .forEachRemaining(
            entry -> {
              String key = entry.getKey();
              JsonNode value = entry.getValue();
              // 不参与当前表单映射的附加字段（如 SR 的 djtjg）只随原报文保存。
              if (!definedFields.contains(key) || value.isNull()) return;
              if (numericFields.contains(key)) {
                BigDecimal parsed = decimal(value, path + "." + key, key);
                if (parsed == null) return;
                int scale = 6, integerDigits = 12;
                if (header && prices.contains(key)) {
                  scale = 2;
                  integerDigits = 10;
                }
                if (!header && (costs.contains(key) || srBatch && key.equals("yjnylwz"))) {
                  scale = 4;
                  integerDigits = 8;
                }
                // 只转万只会增加四位小数，保证目标 annual_volume(18,6) 可精确保存。
                if (!header && process.equals("FI-SC-020") && key.equals("yjnylz")) scale = 2;
                BigDecimal number = parsed.stripTrailingZeros();
                if (number.scale() > scale || (long) number.precision() - number.scale() > integerDigits)
                  fail(
                      path + "." + key,
                      "超出核算数据列精度，最多" + integerDigits + "位整数、" + scale + "位小数；请核对原单数值");
              } else {
                int limit = 0;
                if (header) {
                  if (Set.of(
                          "sqr", "sqdw", "sqbm", "sqcs", "ssgs", "frzz", "syb", "cpsyb", "sssybdx",
                          "cpsx", "cpsx1", "mytk", "jsy", "qyg")
                      .contains(key)) limit = 128;
                  if (key.equals("khmc")) limit = 255;
                  if (Set.of("xsjgldqk", "tjldfs", "xsjgsfld").contains(key)) limit = 64;
                  if (key.equals("bz")) limit = 500;
                } else {
                  if (Set.of("cpmc", "pm", "lh", "shxh", "gg", "khmc", "khbm").contains(key))
                    limit = 255;
                  if (Set.of("bzfs", "cpxz").contains(key)
                      || process.equals("FI-SC-020") && key.equals("khbm")) limit = 128;
                }
                if (Set.of("sqsj", "sqrq", "cbsxrq", "sfscbj", "sfyrzxq", "sfzbxqjzdbhcp",
                        "sftghwshxs", "sftghwshxszjzd", "sftghwckfzdkh", "cbyxqy1", "cbyxq1", "xpjgyxq", "cbyxq")
                    .contains(key)) limit = 2000;
                if (limit == 0) return;
                if (!value.isTextual()) fail(path + "." + key, "须为单个字符串或null");
                if (value.textValue().length() > limit)
                  fail(path + "." + key, "超出核算数据列长度，最多" + limit + "字");
              }
            });
  }

  private static void object(JsonNode node, String path, Set<String> allowed) {
    if (!node.isObject()) fail(path, "须为JSON对象");
    node.fieldNames()
        .forEachRemaining(
            k -> {
              if (!allowed.contains(k)) fail(path + "." + k, "不属于当前表单的接口字段");
            });
  }

  private static String text(JsonNode n, String key, int max) {
    JsonNode v = n.path(key);
    if (!v.isTextual()
        || v.textValue().isBlank()
        || v.textValue().length() > max
        || !v.textValue().equals(v.textValue().trim())
        || v.textValue().chars().anyMatch(Character::isISOControl))
      fail(key, "须为不含控制字符的非空字符串，最长" + max + "字");
    return v.textValue();
  }

  private static long positive(JsonNode n, String path) {
    if (n.isIntegralNumber() && n.canConvertToLong() && n.longValue() > 0) return n.longValue();
    if (n.isTextual() && n.textValue().trim().matches("[0-9]+")) {
      try {
        long value = Long.parseLong(n.textValue().trim());
        if (value > 0) return value;
      } catch (NumberFormatException ignored) {
        // 超出 long 范围的行号与其他非法行号使用相同的字段错误。
      }
    }
    fail(path, "须为正整数或正整数字符串");
    return 0;
  }

  /** OA 可发送数值或数字文本；原报文不修改，统一按十进制检查，禁止浮点转换和补零。 */
  private static BigDecimal decimal(JsonNode value, String path, String label) {
    if (value.isNull() || value.isTextual() && value.textValue().isBlank()) return null;
    try {
      if (value.isNumber()) return value.decimalValue();
      if (value.isTextual()) return new BigDecimal(value.textValue().trim());
    } catch (NumberFormatException ignored) {
      // 错误消息只描述字段，不回显来源正文。
    }
    fail(path, label + "须为JSON数值、可解析的数字字符串或null");
    return null;
  }

  private static String value(JsonNode n, String k) {
    JsonNode v = n.path(k);
    return v.isNull() || v.isMissingNode() || v.asText().isBlank() ? null : v.asText().trim();
  }

  private static String identity(String s) {
    return "/".equals(s) ? null : s;
  }

  private static String scale(String n, int power) {
    return n == null ? null : new BigDecimal(n).scaleByPowerOfTen(power).toPlainString();
  }

  private static Boolean bool(JsonNode n, String k) {
    yesNo(n, k, "mainData." + k);
    return value(n, k) == null ? null : "是".equals(value(n, k));
  }

  private static void yesNo(JsonNode n, String k, String path) {
    String v = value(n, k);
    if (v != null && !Set.of("是", "否").contains(v)) fail(path, "须为是、否或null");
  }

  private static String date(String s, String path) {
    if (s == null) return null;
    try {
      if (s.length() == 16)
        return LocalDateTime.parse(
                s,
                DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
                    .withResolverStyle(ResolverStyle.STRICT))
            .toLocalDate()
            .toString();
      return LocalDate.parse(s).toString();
    } catch (RuntimeException ex) {
      fail(path, "日期格式须为YYYY-MM-DD或YYYY-MM-DD HH:mm");
      return null;
    }
  }

  private static List<Field> concat(List<Field> a, List<Field> b) {
    List<Field> out = new ArrayList<>(a);
    out.addAll(b);
    return out;
  }

  private static void missing(
      List<OaQuotationResponse.InputIssue> issues,
      JsonNode n,
      String key,
      String label,
      String code,
      String table,
      String row) {
    if (value(n, key) == null)
      issues.add(
          new OaQuotationResponse.InputIssue(
              "mainData." + key,
              table,
              row,
              code,
              "BLOCKER",
              "BUSINESS_SOURCE",
              label + "未填写，请完善原单；不能用默认值代替"));
  }

  private static void fail(String field, String message) {
    throw new OaQuotationValidationException(field, message);
  }
}
