package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 在任务指定的 U9 物料组织中，把电子图库图号匹配为正式料号。 */
@Component
public class ElectronicDrawingMaterialMatcher {
  private final MaterialMasterRawMapper mapper;
  private final DrawingMatchRules rules;

  public ElectronicDrawingMaterialMatcher(MaterialMasterRawMapper mapper, DrawingMatchRules rules) {
    this.mapper = mapper;
    this.rules = rules;
  }

  public List<Match> match(String materialOrganizationCode, List<Input> sourceNodes) {
    String organization = required(materialOrganizationCode, "物料组织不能为空");
    List<Input> nodes = sourceNodes == null ? List.of() : sourceNodes;
    Set<String> drawingCodes =
        nodes.stream()
            .map(Input::drawingCode)
            .map(ElectronicDrawingMaterialMatcher::normalize)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    // 明细的“图号”有时已经是本组织的 U9 料号。精确命中不要求档案另填图号。
    var byCode = drawingCodes.isEmpty() ? Map.<String, List<MaterialMasterRaw>>of()
        : mapper.selectByLatestBatchAndCodes(drawingCodes, null, organization).stream()
            .filter(row -> normalize(row.getMaterialCode()) != null)
            .collect(Collectors.groupingBy(row -> normalize(row.getMaterialCode())));
    drawingCodes.removeAll(byCode.keySet());
    List<String> suffixes = drawingCodes.isEmpty() ? List.of() : rules.enabledSuffixes(organization);
    Set<String> lookupCodes = new LinkedHashSet<>(drawingCodes);
    for (String drawing : drawingCodes) {
      for (String suffix : suffixes) lookupCodes.addAll(withSuffix(drawing, suffix));
    }
    List<MaterialMasterRaw> candidates = lookupCodes.isEmpty()
        ? List.of() : mapper.selectByDrawingNumbers(lookupCodes, organization);
    Map<String, List<MaterialMasterRaw>> byDrawing =
        candidates.stream()
            .filter(
                row -> text(row.getMaterialCode()) != null && normalize(row.getDrawingNo()) != null)
            .collect(Collectors.groupingBy(row -> normalize(row.getDrawingNo())));

    List<Match> matches = new ArrayList<>();
    for (Input node : nodes) {
      String identity = normalize(node.drawingCode());
      List<Option> options = identity == null
          ? List.of() : byCode.containsKey(identity)
              ? toOptions(byCode.get(identity), "MATERIAL_CODE")
              : options(identity, suffixes, byDrawing);
      Status status =
          options.isEmpty()
              ? Status.UNMATCHED
              : options.size() == 1 ? Status.AUTO_MATCHED : Status.AMBIGUOUS;
      matches.add(
          new Match(
              node.sourceSequence(),
              node.sourceRowNumber(),
              node.drawingCode(),
              node.sourceName(),
              status,
              status == Status.AUTO_MATCHED ? options.getFirst().materialCode() : null,
              options));
    }
    return List.copyOf(matches);
  }

  /** Only the automatic choices in an editable draft can follow a changed rule. */
  public Map<Long, Match> changedAutomaticMatches(
      String organization, List<ElectronicDrawingSourceNode> rows) {
    var automatic = rows.stream()
        .filter(row -> ElectronicDrawingSourceNode.MATCH_AUTO.equals(row.getMatchStatus()))
        .toList();
    if (automatic.isEmpty()) return Map.of();
    var current = match(organization, automatic.stream()
        .map(row -> new Input(row.getSourceSequence(), row.getSourceRowNo(),
            row.getDrawingCode(), row.getSourceName())).toList());
    var replacements = new LinkedHashMap<Long, Match>();
    for (int i = 0; i < automatic.size(); i++) {
      var row = automatic.get(i);
      var result = current.get(i);
      if (!Objects.equals(row.getResolvedMaterialCode(), result.selectedMaterialCode())
          || !row.getMatchStatus().equals(result.status().name())) {
        replacements.put(row.getId(), result);
      }
    }
    return replacements;
  }

  public static List<ElectronicDrawingSourceNode> project(
      List<ElectronicDrawingSourceNode> rows, Map<Long, Match> replacements) {
    if (replacements.isEmpty()) return rows;
    return rows.stream().map(row -> {
      var match = replacements.get(row.getId());
      if (match == null) return row;
      var copy = new ElectronicDrawingSourceNode();
      BeanUtils.copyProperties(row, copy);
      copy.setMatchStatus(match.status().name());
      copy.setResolvedMaterialCode(match.selectedMaterialCode());
      return copy;
    }).toList();
  }

  private List<Option> options(String drawing, List<String> suffixes,
      Map<String, List<MaterialMasterRaw>> byDrawing) {
    for (String suffix : suffixes) {
      List<MaterialMasterRaw> candidates = withSuffix(drawing, suffix).stream()
          .flatMap(code -> byDrawing.getOrDefault(code, List.of()).stream())
          .toList();
      if (!candidates.isEmpty()) return toOptions(candidates, "DRAWING_SUFFIX");
    }
    return toOptions(byDrawing.getOrDefault(drawing, List.of()), "DRAWING_NO");
  }

  private static List<String> withSuffix(String drawing, String suffix) {
    if (suffix.startsWith("(")) {
      return List.of(drawing + suffix, drawing + suffix.replace('(', '（').replace(')', '）'));
    }
    return List.of(drawing + suffix);
  }

  private List<Option> toOptions(List<MaterialMasterRaw> rows, String matchedBy) {
    return rows.stream()
        .map(row -> option(row, matchedBy))
        .sorted(Comparator.comparing(Option::materialCode))
        .toList();
  }

  private Option option(MaterialMasterRaw row, String matchedBy) {
    return new Option(
        text(row.getMaterialCode()),
        text(row.getMaterialName()),
        text(row.getMaterialSpec()),
        text(row.getMaterialModel()),
        text(row.getDrawingNo()),
        text(row.getShapeAttr()),
        text(row.getUnit()),
        text(row.getMainCategoryCode()),
        text(row.getMainCategoryName()),
        matchedBy);
  }

  private static String normalize(String value) {
    String text = text(value);
    return text == null ? null : text.toUpperCase(Locale.ROOT);
  }

  private static String required(String value, String message) {
    String result = text(value);
    if (result == null) throw new IllegalArgumentException(message);
    return result;
  }

  private static String text(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }

  /** 匹配只读行身份与图号，不依赖 Excel 或 PDF 协议，也不合并重复图号行。 */
  public record Input(
      String sourceSequence, int sourceRowNumber, String drawingCode, String sourceName) {}

  public enum Status {
    AUTO_MATCHED,
    UNMATCHED,
    AMBIGUOUS,
    CONFIRMED
  }

  public record Match(
      String sourceSequence,
      int sourceRowNumber,
      String drawingCode,
      String sourceName,
      Status status,
      String selectedMaterialCode,
      List<Option> options) {
    public Match {
      options = options == null ? List.of() : List.copyOf(options);
    }
  }

  public record Option(
      String materialCode,
      String materialName,
      String materialSpec,
      String materialModel,
      String drawingNo,
      String materialNature,
      String unit,
      String mainCategoryCode,
      String mainCategoryName,
      String matchedBy) {}
}
