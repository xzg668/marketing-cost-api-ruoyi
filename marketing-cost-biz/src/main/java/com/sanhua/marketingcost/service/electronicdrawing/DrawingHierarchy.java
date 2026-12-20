package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.dto.electronicdrawing.DrawingVerificationWorkspace.HierarchyIssue;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationSummary;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.Nature;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialMatcher.Input;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** 序号代表层级。全表只有递增的一级序号时，制造件的子项不能靠 U9 补出。 */
@Component
public class DrawingHierarchy {
  public static final String ERROR = "DRAWING_HIERARCHY_INVALID";
  public static final String MESSAGE = "电子图库层级有错误，请联系技术重新上传";
  private final ElectronicDrawingMaterialMatcher materials;

  public DrawingHierarchy(ElectronicDrawingMaterialMatcher materials) {
    this.materials = materials;
  }

  public static boolean isError(String message) {
    return message != null && message.startsWith(MESSAGE);
  }

  String problem(String organization, String drawingNo, DrawingVerificationSummary summary) {
    var rows = manufacturedRows(organization, drawingNo, summary);
    if (rows.isEmpty()) return null;
    String first = rows.stream().limit(2)
        .map(row -> "第 %d 行（序号 %s），图号 %s".formatted(row.rowNumber(), row.sequence(), row.drawingNo()))
        .collect(java.util.stream.Collectors.joining("。"));
    String count = rows.size() > 2 ? " 等 " + rows.size() + " 行" : "";
    return MESSAGE + "。原 PDF 明细中制造件未列下级。" + first + count;
  }

  List<HierarchyIssue> manufacturedRows(
      String organization, String drawingNo, DrawingVerificationSummary summary) {
    String group = DrawingProductGroup.keyFor(summary, drawingNo);
    if (group == null) return List.of();
    var rows = summary.data().get(group).params().items();
    var inputs = new ArrayList<Input>();
    BigInteger previous = null;
    for (int i = 0; i < rows.size(); i++) {
      var row = rows.get(i);
      String code = DrawingJsonNodes.drawingCode(row.code());
      if (code == null || code.isBlank()) continue;
      String number = DrawingJsonNodes.hierarchyNumber(row.no());
      if (number == null || number.contains(".")) return List.of();
      var current = new BigInteger(number);
      if (previous != null && current.compareTo(previous) <= 0) return List.of();
      previous = current;
      inputs.add(new Input(number, i + 1, code, row.name()));
    }
    if (inputs.isEmpty()) return List.of();
    return materials.match(organization, inputs).stream()
        .filter(match -> match.options().stream()
            .anyMatch(option -> Nature.identify(option.materialNature()) == Nature.MANUFACTURE))
        .map(match -> new HierarchyIssue(match.sourceRowNumber(), match.sourceSequence(), match.drawingCode()))
        .toList();
  }
}
