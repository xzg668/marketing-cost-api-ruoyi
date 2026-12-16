package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationSummary;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 从完整证据提取已经核实归属的产品组；原始九字段仍以不可变结果为准。 */
public final class DrawingJsonNodes {
  private static final Pattern CELL_SPACES = Pattern.compile("(?U)\\s+");
  private static final Pattern CELL_EDGE_SPACES = Pattern.compile("(?U)^\\s+|\\s+$");
  private static final Pattern CODE_LINE_WRAP = Pattern.compile("\\h*\\R\\h*");

  private DrawingJsonNodes() {}

  public static List<ElectronicDrawingSourceNode> forProduct(
      DrawingVerificationSummary summary, String drawingNo) {
    String key = DrawingProductGroup.keyFor(summary, drawingNo);
    var drawing = key == null ? null : summary.data().get(key);
    if (DrawingProductGroup.hasNoRows(summary, drawingNo)) {
      throw invalid(DrawingProductGroup.NO_DETAILS_MESSAGE + "，图号 " + drawingNo);
    }
    if (drawing == null || drawing.params().items().isEmpty()) {
      throw invalid("已接收明细中没有本产品图号的有效行：" + drawingNo);
    }
    int group = new ArrayList<>(summary.data().keySet()).indexOf(key) + 1;
    var nodes = new ArrayList<ElectronicDrawingSourceNode>();
    int position = 0;
    for (var row : drawing.params().items()) {
      int line = ++position;
      // 无图号行只留在原始回包中，不参与字段校验、层级判断和计价。
      String code = drawingCode(row.code());
      if (code == null || code.isBlank()) continue;
      String location = "图号 " + drawingNo + " 第 " + line + " 行";
      var node = new ElectronicDrawingSourceNode();
      node.setSourceRowNo(line);
      // 行身份保持稳定；层级序号另行解析，不能改变原始结果或已有节点身份。
      node.setSourceSequence("G" + group + ":R" + line);
      node.setDrawingCode(bounded(code, 128, location + "图号"));
      node.setSourceName(required(displayText(row.name()), 180, location + "名称"));
      node.setQty(decimal(compactNumber(row.qty()), true, location + "数量"));
      node.setMaterial(bounded(displayText(row.mat()), 255, location + "材料"));
      node.setImportanceClass(bounded(displayText(row.grade()), 64, location + "重要性"));
      node.setHsfRiskClass(bounded(displayText(row.hsf()), 64, location + "HSF 风险"));
      String weight = compactNumber(row.weight());
      if (weight != null && !weight.isEmpty()) {
        node.setReferenceWeight(decimal(weight, false, location + "单重"));
      }
      // 用户已明确当前 PDF 单重统一为克；原始九字段响应仍完整保留。
      node.setReferenceWeightUnit(node.getReferenceWeight() == null ? null : "g");
      node.setSourceRemark(bounded(displayText(row.note()), 1000, location + "备注"));
      node.setMatchStatus(ElectronicDrawingSourceNode.MATCH_UNMATCHED);
      nodes.add(node);
    }
    if (nodes.isEmpty()) throw invalid("图号 " + drawingNo + " 的明细均无图号，无法生成计价树");
    restoreParents(drawing.params().items(), nodes, drawingNo);
    return List.copyOf(nodes);
  }

  private static void restoreParents(
      List<DrawingVerificationSummary.Item> rows,
      List<ElectronicDrawingSourceNode> nodes,
      String drawingNo) {
    List<String> numbers = nodes.stream()
        .map(node -> hierarchyNumber(rows.get(node.getSourceRowNo() - 1).no())).toList();
    if (numbers.stream().noneMatch(no -> no != null && no.contains("."))) return;
    Map<String, Integer> positions = new LinkedHashMap<>();
    for (int i = 0; i < numbers.size(); i++) {
      String number = numbers.get(i);
      if (number == null)
        throw invalid("图号 " + drawingNo + " 第 " + nodes.get(i).getSourceRowNo() + " 行缺少有效层级序号");
      if (positions.putIfAbsent(number, i) != null)
        throw invalid("图号 " + drawingNo + " 的层级序号重复：" + number);
    }
    for (int i = 0; i < numbers.size(); i++) {
      String number = numbers.get(i);
      int dot = number.lastIndexOf('.');
      if (dot < 0) continue;
      String parent = number.substring(0, dot);
      Integer position = positions.get(parent);
      if (position == null) throw invalid("图号 " + drawingNo + " 序号 " + number + " 缺少父项 " + parent);
      nodes.get(i).setParentSourceSequence(nodes.get(position).getSourceSequence());
    }
  }

  private static String hierarchyNumber(String raw) {
    String number = compactNumber(raw);
    return number != null && number.matches("[0-9]+(?:\\.[0-9]+)*") ? number : null;
  }

  // PDF 窄列可能拆开单个数值，图库也可能以字面转义符表示换行。
  private static String compactNumber(String value) {
    return value == null ? null : CELL_SPACES.matcher(expandLineBreaks(value)).replaceAll("");
  }

  private static String drawingCode(String value) {
    if (value == null) return null;
    // 拼接 PDF 折行，保留图号内原有的水平空格供 U9 精确匹配。
    String joined = CODE_LINE_WRAP.matcher(expandLineBreaks(value)).replaceAll("");
    return CELL_EDGE_SPACES.matcher(joined).replaceAll("");
  }

  private static String expandLineBreaks(String value) {
    return value.replace("\\r", "\r").replace("\\n", "\n");
  }

  private static String displayText(String value) {
    return value == null ? null : CELL_SPACES.matcher(value).replaceAll(" ").trim();
  }

  private static BigDecimal decimal(String value, boolean positive, String field) {
    if (value == null || value.isEmpty()) throw invalid(field + "未填写，不能生成计算用量");
    BigDecimal parsed;
    try {
      parsed = new BigDecimal(value);
    } catch (NumberFormatException invalid) {
      throw invalid(field + "不是有效数字");
    }
    var normalized = parsed.stripTrailingZeros();
    if (parsed.signum() < 0 || positive && parsed.signum() == 0) {
      throw invalid(field + (positive ? "必须大于零" : "不能为负数"));
    }
    if (normalized.scale() > 8 || normalized.precision() - normalized.scale() > 12) {
      throw invalid(field + "超出计算精度，原文已保留，请核对后确认");
    }
    return parsed;
  }

  private static String required(String value, int limit, String field) {
    if (value == null || value.isBlank()) throw invalid(field + "未填写");
    return bounded(value, limit, field);
  }

  private static String bounded(String value, int limit, String field) {
    if (value != null && value.codePointCount(0, value.length()) > limit)
      throw invalid(field + "超出业务字段长度，完整原文已保留");
    return value;
  }

  private static ElectronicDrawingSourceImportException invalid(String message) {
    return new ElectronicDrawingSourceImportException(
        ElectronicDrawingSourceImportException.SOURCE_INVALID, message);
  }
}
