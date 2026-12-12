package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.entity.monthly.OdsMaterialPriceRow;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Saved costs supply the original bands. Finance publishes complete replacements for a month. */
@Service
public class MonthlyTierData {
  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate named;
  private final MonthlyPriceDocumentCodec codec;

  public MonthlyTierData(JdbcTemplate jdbc, MonthlyPriceDocumentCodec codec) {
    this.jdbc = jdbc;
    this.named = new NamedParameterJdbcTemplate(jdbc);
    this.codec = codec;
  }

  public record Scope(String month, String organization, String materialCode, String specification,
      String supplierCode, String unit) {
    public Scope {
      month = YearMonth.parse(month).toString();
      organization = required(organization, "取价组织");
      if (!Set.of("210", "220").contains(organization)) throw new IllegalArgumentException("取价组织无效");
      materialCode = required(materialCode, "料号");
      specification = text(specification);
      supplierCode = required(supplierCode, "供应商编码");
      unit = required(unit, "单位");
    }
  }

  public record Band(BigDecimal lower, BigDecimal upper, BigDecimal price, boolean adopted, Long sourceId) {
    public Band(BigDecimal lower, BigDecimal upper, BigDecimal price, boolean adopted) {
      this(lower, upper, price, adopted, null);
    }
    public Band {
      if (lower == null || lower.signum() < 0 || price == null || price.signum() < 0
          || upper != null && upper.compareTo(lower) <= 0)
        throw new IllegalArgumentException("阶梯下限、上限或未税单价无效");
      lower = decimal(lower, 12, 6);
      upper = upper == null ? null : decimal(upper, 12, 6);
      price = decimal(price, 24, 8);
    }
  }

  public record Document(Scope scope, OdsMaterialPriceRow source, List<Band> bands) {
    public Document { bands = List.copyOf(bands); }
    public String approvalNo() {
      var approval = PurchasePriceApproval.parse(source.getSource());
      return approval == null ? text(source.getSource()) : approval.documentNumber();
    }
  }
  public record Group(String id, long revision, Document document) {
    public String getApprovalNo() { return document.approvalNo(); }
  }
  public record Selection(Scope scope, long expectedRevision, Integer bandIndex) {}
  public record ImportGroup(Scope scope, String approvalNo, List<Band> bands) {}
  public record Page(String month, List<Group> rows, int total) {}
  private record Saved(long id, String month, String evidence, String firstUse) {}

  public Page page(String unit, String month, String code, int page, int size) {
    month = month(month);
    var groups = list(unit, month, code);
    int limit = Math.max(1, Math.min(size, 100));
    int start = (int) Math.min(groups.size(), (long) (Math.max(1, page) - 1) * limit);
    return new Page(month, groups.subList(start, Math.min(start + limit, groups.size())), groups.size());
  }

  public List<Group> list(String unit, String month, String code) {
    if (!"COMMERCIAL".equals(unit)) return List.of();
    month = month(month);
    String material = text(code);
    var result = new LinkedHashMap<String, Group>();
    // A successful cost makes its immutable evidence available immediately, including older costs.
    var captured = jdbc.query("""
        SELECT p.id,p.pricing_month,p.source_evidence_json
        FROM lp_material_monthly_price p
        WHERE p.business_unit_type=? AND p.pricing_month=? AND p.source_type='ODS_TIER'
        AND (?='' OR p.material_code=?)
        AND EXISTS (SELECT 1 FROM lp_cost_run_part_item part
          JOIN lp_quote_cost_run_version v ON v.id=part.cost_run_version_id
          WHERE part.monthly_price_id=p.id AND v.status IN ('SUCCESS','CONFIRMED','HISTORY'))
        ORDER BY p.id
        """, (rs, index) -> new Saved(rs.getLong(1), rs.getString(2), rs.getString(3), null),
        unit, month, material, material);
    for (var saved : captured) {
      var group = captured(saved);
      if (group != null) result.put(group.id(), group);
    }
    jdbc.query("""
        SELECT scope_hash,revision,document_json FROM lp_monthly_tier_data
        WHERE business_unit_type=? AND pricing_month=? AND (?='' OR material_code=?)
        """, (rs, index) -> group(rs.getString(1), rs.getLong(2), rs.getString(3)),
        unit, month, material, material).forEach(group -> result.put(group.id(), group));
    return result.values().stream().sorted(Comparator.comparing((Group g) -> g.document().scope().materialCode())
        .thenComparing(g -> g.document().scope().organization())
        .thenComparing(g -> g.document().scope().specification())
        .thenComparing(g -> g.document().scope().supplierCode())
        .thenComparing(g -> g.document().scope().unit())).toList();
  }

  /** Only edited sets need an overlay; unedited prices retain the existing ODS selection path. */
  List<Group> edits(String unit, String month, String org, Collection<String> codes) {
    if (codes.isEmpty()) return List.of();
    return named.query("""
        SELECT scope_hash,revision,document_json FROM lp_monthly_tier_data
        WHERE business_unit_type=:unit AND pricing_month=:month AND organization_code=:org AND material_code IN (:codes)
        """, Map.of("unit", unit, "month", month, "org", org, "codes", codes),
        (rs, index) -> group(rs.getString(1), rs.getLong(2), rs.getString(3)));
  }

  @Transactional
  public boolean select(String unit, Selection selection, String actor) {
    if (selection == null || selection.scope() == null) throw new IllegalArgumentException("缺少阶梯数据范围");
    var group = current(unit, selection.scope());
    if (group.revision() != selection.expectedRevision())
      throw new IllegalArgumentException("阶梯数据已更新，请刷新后再选择");
    var index = selection.bandIndex();
    if (index != null && (index < 0 || index >= group.document().bands().size()))
      throw new IllegalArgumentException("所选档位已不存在，请刷新");
    var bands = new ArrayList<Band>();
    for (var band : group.document().bands())
      bands.add(new Band(band.lower(), band.upper(), band.price(), Objects.equals(index, bands.size()), band.sourceId()));
    if (!save(unit, group, bands, actor)) return false;
    var scope = group.document().scope();
    retirePrices(unit, scope.month(), Set.of(scope));
    return true;
  }

  @Transactional
  public int importGroups(String unit, List<ImportGroup> groups, String actor) {
    if (groups.isEmpty()) throw new IllegalArgumentException("工作表没有可导入的档位");
    var ordered = new TreeMap<String, ImportGroup>();
    for (var input : groups) {
      if (ordered.putIfAbsent(id(input.scope()), input) != null)
        throw new IllegalArgumentException("同一套阶梯出现重复分组");
    }
    int changed = 0;
    var scopesByMonth = new TreeMap<String, Set<Scope>>();
    for (var input : ordered.values()) {
      var group = current(unit, input.scope());
      if (!group.document().approvalNo().equals(input.approvalNo()))
        throw new IllegalArgumentException("原阶梯审批单已更新，请重新导出：" + input.scope().materialCode());
      if (input.bands().size() != group.document().bands().size())
        throw new IllegalArgumentException("请导入这套阶梯的全部档位：" + input.scope().materialCode());
      if (save(unit, group, input.bands(), actor)) {
        changed++;
        scopesByMonth.computeIfAbsent(input.scope().month(), ignored -> new HashSet<>()).add(input.scope());
      }
    }
    scopesByMonth.forEach((month, scopes) -> retirePrices(unit, month, scopes));
    return changed;
  }

  private Group current(String unit, Scope scope) {
    if (!"COMMERCIAL".equals(unit)) throw new IllegalArgumentException("当前业务单元不适用阶梯数据维护");
    String id = id(scope);
    return list(unit, scope.month(), scope.materialCode()).stream().filter(group -> group.id().equals(id))
        .findFirst().orElseThrow(() -> new IllegalArgumentException("未找到本月已采用过的阶梯数据"));
  }

  private boolean save(String unit, Group group, List<Band> raw, String actor) {
    var validated = validate(raw);
    var bands = new ArrayList<Band>();
    for (var band : validated) {
      var original = group.document().bands().get(bands.size());
      bands.add(new Band(band.lower(), band.upper(), band.price(), band.adopted(), original.sourceId()));
    }
    if (bands.equals(group.document().bands())) return false;
    var scope = group.document().scope();
    // Acquire this key before retiring any adopted facts, in the same order as adoption.
    jdbc.update("""
        INSERT INTO lp_monthly_tier_data(scope_hash,business_unit_type,pricing_month,organization_code,
          material_code,revision,document_json,updated_by) VALUES (?,?,?,?,?,0,?,?)
        ON DUPLICATE KEY UPDATE scope_hash=scope_hash
        """, group.id(), unit, scope.month(), scope.organization(), scope.materialCode(),
        codec.encode(group.document()), actor);
    int changed = jdbc.update("""
        UPDATE lp_monthly_tier_data SET revision=revision+1,document_json=?,updated_by=?
        WHERE scope_hash=? AND business_unit_type=? AND revision=?
        """, codec.encode(new Document(scope, group.document().source(), bands)), actor,
        group.id(), unit, group.revision());
    if (changed != 1) throw new IllegalArgumentException("阶梯数据已更新，请刷新后重试");
    return true;
  }

  private void retirePrices(String unit, String month, Set<Scope> scopes) {
    var rows = jdbc.query("""
        SELECT id,pricing_month,IF(source_type='ODS_TIER',source_evidence_json,NULL),first_use_json
        FROM lp_material_monthly_price
        WHERE business_unit_type=? AND pricing_month=? AND disabled=0 AND superseded_by_finance_batch_id IS NULL
        ORDER BY family_hash,applicability_hash,id FOR UPDATE
        """, (rs, index) -> new Saved(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)),
        unit, month);
    var retired = new LinkedHashSet<Long>();
    var dependencies = new LinkedHashMap<Long, Set<Long>>();
    for (var row : rows) {
      if (row.evidence() != null) {
        var selected = selected(row.evidence());
        if (scopes.contains(scope(row.month(), selected))) retired.add(row.id());
      }
      var parents = new HashSet<Long>();
      codec.decode(row.firstUse(), JsonNode.class).path("dependencies")
          .forEach(ref -> parents.add(ref.path("monthlyPriceId").asLong()));
      if (!parents.isEmpty()) dependencies.put(row.id(), parents);
    }
    boolean progress;
    do {
      progress = false;
      for (var entry : dependencies.entrySet())
        if (!Collections.disjoint(retired, entry.getValue())) progress |= retired.add(entry.getKey());
    } while (progress);
    for (long id : retired) jdbc.update("UPDATE lp_material_monthly_price SET disabled=1 WHERE id=?", id);
  }

  void checkRevisions(Map<String, Long> expected) {
    new TreeMap<>(expected).forEach((key, revision) -> {
      long latest = jdbc.query("SELECT revision FROM lp_monthly_tier_data WHERE scope_hash=? FOR SHARE",
          (rs, index) -> rs.getLong(1), key).stream().findFirst().orElse(0L);
      if (latest != revision) throw new MonthlyPriceProblem(MonthlyAdoptionRetryPolicy.Failure.REPLAN_REQUIRED,
          "当月阶梯数据已更新，请重新取价");
    });
  }

  private Group captured(Saved saved) {
    var source = codec.decode(saved.evidence(), JsonNode.class).path("source");
    if (!source.path("selected").isObject()) return null;
    var selected = codec.readTree(source.path("selected"), OdsMaterialPriceRow.class);
    var scope = scope(saved.month(), selected);
    if (scope == null) return null;
    var bands = new LinkedHashMap<Band, Long>();
    for (var node : source.path("candidates")) {
      var row = codec.readTree(node, OdsMaterialPriceRow.class);
      if (scope.equals(scope(saved.month(), row)) && Objects.equals(row.getSource(), selected.getSource())
          && Objects.equals(row.getEffDate(), selected.getEffDate()) && Objects.equals(row.getExpDate(), selected.getExpDate()))
        bands.putIfAbsent(new Band(row.getJietiDown(), row.getJietiUp(), row.getPrice(), false), row.getId());
    }
    bands.put(new Band(selected.getJietiDown(), selected.getJietiUp(), selected.getPrice(), false), selected.getId());
    return new Group(id(scope), 0, new Document(scope, selected,
        bands.entrySet().stream().map(entry -> {
          var band = entry.getKey();
          return new Band(band.lower(), band.upper(), band.price(), false, entry.getValue());
        }).sorted(Comparator.comparing(Band::lower)).toList()));
  }

  private OdsMaterialPriceRow selected(String evidence) {
    var selected = codec.decode(evidence, JsonNode.class).path("source").path("selected");
    return selected.isObject() ? codec.readTree(selected, OdsMaterialPriceRow.class) : null;
  }

  Scope scope(String month, OdsMaterialPriceRow row) {
    if (row == null) return null;
    String org = switch (text(row.getCompanyName())) {
      case "浙江三花商用制冷有限公司" -> "210";
      case "浙江三花板换科技有限公司" -> "220";
      default -> null;
    };
    if (org == null || text(row.getSupplierCode()).isEmpty() || text(row.getUnit()).isEmpty()
        || text(row.getMaterialCode()).isEmpty()) return null;
    return new Scope(month, org, row.getMaterialCode(), row.getSpec(), row.getSupplierCode(), row.getUnit());
  }

  OdsMaterialPriceRow priceRow(Document doc, Band band) {
    var row = codec.decode(codec.encode(doc.source()), OdsMaterialPriceRow.class);
    row.setId(band.sourceId() == null ? row.getId() : band.sourceId());
    row.setJietiDown(band.lower());
    row.setJietiUp(band.upper());
    row.setPrice(band.price());
    return row;
  }

  String id(Scope scope) { return MonthlyPriceDocumentCodec.sha256(codec.unwrap(codec.encode(scope))); }
  private Group group(String id, long revision, String json) {
    return new Group(id, revision, codec.decode(json, Document.class));
  }

  private static List<Band> validate(List<Band> input) {
    var bands = input.stream().sorted(Comparator.comparing(Band::lower)).toList();
    if (bands.isEmpty() || bands.stream().filter(Band::adopted).count() > 1)
      throw new IllegalArgumentException("每套阶梯最多采用一个档位");
    for (int i = 1; i < bands.size(); i++) {
      var upper = bands.get(i - 1).upper();
      if (upper == null || upper.compareTo(bands.get(i).lower()) > 0)
        throw new IllegalArgumentException("阶梯区间有重叠，请检查上下限");
    }
    return bands;
  }

  static String month(String month) {
    return text(month).isEmpty() ? CostPricingPeriodUtils.currentPricingMonth() : YearMonth.parse(month).toString();
  }
  private static String text(String value) { return value == null ? "" : value.strip(); }
  private static String required(String value, String field) {
    if (text(value).isEmpty()) throw new IllegalArgumentException(field + "不能为空");
    return value.strip();
  }
  private static BigDecimal decimal(BigDecimal value, int wholeDigits, int fractionalDigits) {
    var normalized = value.stripTrailingZeros();
    if ((long) normalized.precision() - normalized.scale() > wholeDigits || normalized.scale() > fractionalDigits)
      throw new IllegalArgumentException("阶梯数值精度超出允许范围");
    return normalized;
  }
}
