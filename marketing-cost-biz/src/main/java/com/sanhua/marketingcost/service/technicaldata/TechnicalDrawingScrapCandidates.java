package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.mapper.EffectiveScrapSql;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/** 根据图库材质提供可供技术确认的回收料，独立于料号的精确映射。 */
@Service
public class TechnicalDrawingScrapCandidates {
  private static final Pattern GRADE = Pattern.compile(
      "(?<![A-Z0-9])(?:[0-9]{1,2}CR[0-9]+(?:[A-Z]+[0-9]*)+|[A-Z]{1,8}[ -]?[0-9]{1,6}[A-Z0-9]*)(?![A-Z0-9])");
  private static final Pattern DIGITS = Pattern.compile("[0-9]+");
  private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]+|[A-Z]+|[0-9]+");
  private static final Pattern SEPARATORS = Pattern.compile("[\\s,，、_-]+");
  private static final Pattern DIMENSION = Pattern.compile("(?:T|D|L|W|R|H)[0-9]+");
  private static final Pattern SPEC_DETAIL = Pattern.compile("(?<![A-Z0-9])(?:[A-Z]+[0-9]*(?:[.][0-9]+)?)(?![A-Z0-9])");
  private final NamedParameterJdbcTemplate jdbc;

  public TechnicalDrawingScrapCandidates(JdbcTemplate jdbc) { this.jdbc = new NamedParameterJdbcTemplate(jdbc); }

  public record Candidate(String materialNo, String name, String unit, String matchedSpecification, boolean exactSpecification) {}

  public List<Candidate> find(String businessUnit, String month, String materialText) {
    String text = normalized(materialText);
    if (businessUnit == null || businessUnit.isBlank() || month == null || month.isBlank() || text.isEmpty()) return List.of();
    String key = grade(text);
    var word = (key.isEmpty() ? WORD : DIGITS).matcher(key.isEmpty() ? text : key);
    if (!word.find()) return List.of();
    String term = word.group();
    if (key.isEmpty() && text.codePoints().noneMatch(Character::isLetter)) return List.of();
    var rows = jdbc.query("""
        SELECT material_name, material_spec, scrap_code, scrap_name, scrap_unit
          FROM (%s) effective
         WHERE scrap_code IS NOT NULL AND TRIM(scrap_code) <> ''
           AND (LOCATE(:term, UPPER(material_name)) > 0 OR LOCATE(:term, UPPER(material_spec)) > 0)
         ORDER BY id DESC
        """.formatted(EffectiveScrapSql.rows(":month", " AND business_unit_type=:unit")),
        Map.of("month", month, "unit", businessUnit, "term", term), (rs, i) -> {
      String spec = rs.getString("material_spec");
      String name = rs.getString("material_name");
      boolean exact = sameSpec(text, spec) || sameSpec(text, name);
      boolean matches = exact || !key.isEmpty() && (hasGrade(spec, key) || hasGrade(name, key));
      // 无牌号时保留完整材质名称，避免仅凭厚度或尺寸推荐废料。
      if (!matches && key.isEmpty() && term.codePoints().anyMatch(Character::isLetter) && term.length() >= 2) {
        String phrase = compact(text);
        matches = compact(name).contains(phrase) || compact(spec).contains(phrase);
      }
      return matches ? new Candidate(rs.getString("scrap_code").trim(), rs.getString("scrap_name"), rs.getString("scrap_unit"),
          spec == null || spec.isBlank() ? name : spec, exact) : null;
    });
    var unique = new LinkedHashMap<String, Candidate>();
    rows.stream().filter(java.util.Objects::nonNull)
        .sorted(Comparator.comparing(Candidate::exactSpecification).reversed()
            .thenComparing(Comparator.comparingInt((Candidate c) -> sharedDetails(text, c.matchedSpecification())).reversed())
            .thenComparing(Candidate::materialNo))
        .forEach(row -> unique.putIfAbsent(row.materialNo().toUpperCase(Locale.ROOT), row));
    return List.copyOf(unique.values());
  }

  private static int sharedDetails(String source, String candidate) {
    var details = SPEC_DETAIL.matcher(normalized(candidate)).results().map(result -> result.group()).collect(java.util.stream.Collectors.toSet());
    return (int) SPEC_DETAIL.matcher(source).results().map(result -> result.group()).distinct().filter(details::contains).count();
  }

  private static String grade(String text) {
    var match = GRADE.matcher(text);
    while (match.find()) {
      String token = compact(match.group());
      if (!DIMENSION.matcher(token).matches()) return token;
    }
    return "";
  }

  private static boolean hasGrade(String value, String expected) {
    var match = GRADE.matcher(normalized(value));
    while (match.find()) if (expected.equals(compact(match.group()))) return true;
    return false;
  }

  private static boolean sameSpec(String left, String right) {
    return right != null && compact(left).equals(compact(right));
  }

  private static String compact(String value) { return SEPARATORS.matcher(normalized(value)).replaceAll(""); }
  private static String normalized(String value) {
    return value == null ? "" : Normalizer.normalize(value, Normalizer.Form.NFKC).trim().toUpperCase(Locale.ROOT);
  }
}
