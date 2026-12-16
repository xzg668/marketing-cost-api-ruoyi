package com.sanhua.marketingcost.service.costing;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** 仅在接收新产品行或明确修改选择时使用。核算始终读取该报价行已保存的选择。 */
@Service
public class OemProductDefaults {
  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate named;
  private final QuoteItemOemStore selections;

  public OemProductDefaults(JdbcTemplate jdbc, QuoteItemOemStore selections) {
    this.jdbc = jdbc;
    this.named = new NamedParameterJdbcTemplate(jdbc);
    this.selections = selections;
  }

  public record Product(String unit, String code, String model, String spec, String name) {
    private static final Set<String> PLACEHOLDERS = Set.of("/", "／", "-", "－", "—", "\\", "＼");

    public Product {
      code = StringUtils.hasText(code) ? code.strip() : null;
    }

    public static Product from(OaForm form, OaFormItem item) {
      String unit = unitOf(form.getBusinessUnitType(), item);
      return new Product(unit, item.getMaterialNo(), item.getSunlModel(), item.getSpec(), item.getProductName());
    }

    public static String unitOf(String formUnit, OaFormItem item) {
      return StringUtils.hasText(item.getBusinessUnitType()) ? item.getBusinessUnitType() : formUnit;
    }

    public boolean reusable() {
      return StringUtils.hasText(unit) && !"UNKNOWN".equals(unit)
          && code != null && !PLACEHOLDERS.contains(code) && !code.startsWith("@RATE:");
    }
  }

  public record Entry(long id, String productCode, String productName, String productModel, String productSpec,
      boolean oem, boolean auxiliaryRequired, boolean toolingOverhaulIncluded, long revision, LocalDateTime updatedAt) {
    public QuoteItemOem choice() {
      return new QuoteItemOem(oem, auxiliaryRequired, toolingOverhaulIncluded);
    }
  }

  // default_oem 为空的历史行从未设置过产品选择。旧 oem_rate 不能成为判断条件。
  private static final String COLUMNS = """
      SELECT id,product_code,product_name,product_model,product_spec,default_oem,auxiliary_required,
             tooling_overhaul_included,revision,choices_updated_at FROM lp_oem_product_config
      """;
  private static final String CONFIGURED = " AND default_oem IS NOT NULL AND product_code NOT LIKE '@RATE:%' ";

  private static Entry entry(ResultSet rs, int row) throws SQLException {
    return new Entry(rs.getLong("id"), rs.getString("product_code"), rs.getString("product_name"),
        rs.getString("product_model"), rs.getString("product_spec"), rs.getBoolean("default_oem"),
        rs.getBoolean("auxiliary_required"), rs.getBoolean("tooling_overhaul_included"), rs.getLong("revision"),
        rs.getObject("choices_updated_at", LocalDateTime.class));
  }

  /** 同单同料号可以重复，按业务单元批读后分别映射到行。 */
  public Map<Long, Entry> forItems(OaForm form, List<OaFormItem> items) {
    Map<String, Map<String, List<Long>>> byUnit = new LinkedHashMap<>();
    for (var item : items) {
      var product = Product.from(form, item);
      if (product.reusable()) {
        byUnit.computeIfAbsent(product.unit(), k -> new LinkedHashMap<>())
            .computeIfAbsent(product.code(), k -> new java.util.ArrayList<>()).add(item.getId());
      }
    }
    Map<Long, Entry> byId = new HashMap<>();
    byUnit.forEach((unit, codes) -> {
      List<Entry> defaults = named.query(COLUMNS + """
          WHERE business_unit_type=:unit AND product_code IN (:codes)
          """ + CONFIGURED, Map.of("unit", unit, "codes", codes.keySet()), OemProductDefaults::entry);
      for (var record : defaults) {
        for (Long id : codes.getOrDefault(record.productCode(), List.of())) byId.put(id, record);
      }
    });
    return byId;
  }

  public void applyToNewItems(OaForm form, List<OaFormItem> items) {
    forItems(form, items).forEach((id, entry) -> {
      if (entry.oem()) selections.save(form.getId(), id, entry.choice());
    });
  }

  public void replaceProduct(OaForm form, OaFormItem item) {
    var entry = forItems(form, List.of(item)).get(item.getId());
    selections.save(form.getId(), item.getId(), entry == null ? QuoteItemOem.ORDINARY : entry.choice());
  }

  public Entry lock(Product product) {
    if (!product.reusable()) return null;
    return jdbc.query(COLUMNS + " WHERE business_unit_type=? AND product_code=? FOR UPDATE",
        (rs, i) -> rs.getObject("default_oem") == null ? null : entry(rs, i),
        product.unit(), product.code()).stream().filter(Objects::nonNull).findFirst().orElse(null);
  }

  public void remember(Product product, Entry previous, QuoteItemOem choice, Long expectedRevision) {
    if (!product.reusable()) return;
    if (previous != null && previous.choice().equals(choice)) return;
    if (expectedRevision != null && expectedRevision != (previous == null ? 0L : previous.revision())) throw conflict();
    if (previous != null) {
      updateLocked(product.unit(), previous.id(), previous.revision(), choice);
      return;
    }
    // 历史料号首次明确选择时只补设置，保留旧费率及压缩机专用记录。
    int updated = jdbc.update("""
        UPDATE lp_oem_product_config SET default_oem=?,auxiliary_required=?,tooling_overhaul_included=?,
               product_model=COALESCE(NULLIF(?,''),product_model),product_spec=COALESCE(NULLIF(?,''),product_spec),
               product_name=COALESCE(NULLIF(?,''),product_name),choices_updated_at=NOW(3),revision=revision+1
        WHERE business_unit_type=? AND product_code=? AND default_oem IS NULL
        """, choice.enabled(), choice.auxiliaryRequired(), choice.toolingOverhaulIncluded(),
        product.model(), product.spec(), product.name(), product.unit(), product.code());
    if (updated == 1) return;
    try {
      jdbc.update("""
          INSERT INTO lp_oem_product_config(business_unit_type, product_code, product_model, product_spec, product_name,
              default_oem, auxiliary_required, tooling_overhaul_included, choices_updated_at)
          VALUES(?,?,?,?,?,?,?,?,NOW(3))
          """, product.unit(), product.code(), product.model(), product.spec(), product.name(),
          choice.enabled(), choice.auxiliaryRequired(), choice.toolingOverhaulIncluded());
    } catch (DuplicateKeyException concurrentChange) {
      throw conflict();
    }
  }

  @Transactional
  public void update(String unit, long id, long expectedRevision, QuoteItemOem choice) {
    var previous = jdbc.query(COLUMNS + " WHERE business_unit_type=? AND id=? AND revision=?" + CONFIGURED
        + " FOR UPDATE", OemProductDefaults::entry, unit, id, expectedRevision)
        .stream().findFirst().orElseThrow(OemProductDefaults::conflict);
    if (!previous.choice().equals(choice)) updateLocked(unit, id, expectedRevision, choice);
  }

  private void updateLocked(String unit, long id, long expectedRevision, QuoteItemOem choice) {
    int changed = jdbc.update("""
        UPDATE lp_oem_product_config SET default_oem=?,auxiliary_required=?,tooling_overhaul_included=?,
               choices_updated_at=NOW(3),revision=revision+1
        WHERE business_unit_type=? AND id=? AND revision=?
        """ + CONFIGURED, choice.enabled(), choice.auxiliaryRequired(), choice.toolingOverhaulIncluded(),
        unit, id, expectedRevision);
    if (changed != 1) throw conflict();
  }

  @Transactional(readOnly = true)
  public PageResult<Entry> page(String unit, String keyword, int page, int size) {
    if (page < 1 || size < 1 || size > 200) throw new IllegalArgumentException("请核对页码和每页条数");
    String filter = " WHERE business_unit_type=:unit " + CONFIGURED;
    Map<String, Object> params = new HashMap<>();
    params.put("unit", unit);
    if (StringUtils.hasText(keyword)) {
      filter += """
          AND (LOCATE(:q,product_code)>0 OR LOCATE(:q,product_model)>0
             OR LOCATE(:q,product_spec)>0 OR LOCATE(:q,product_name)>0)
          """;
      params.put("q", keyword.trim());
    }
    Long count = named.queryForObject("SELECT COUNT(*) FROM lp_oem_product_config" + filter, params, Long.class);
    params.put("size", size);
    params.put("offset", (page - 1L) * size);
    var list = named.query(COLUMNS + filter + " ORDER BY choices_updated_at DESC,id DESC LIMIT :size OFFSET :offset",
        params, OemProductDefaults::entry);
    return new PageResult<>(list, count);
  }

  private static OptimisticLockingFailureException conflict() {
    return new OptimisticLockingFailureException("同料号的 OEM 默认选择已变化，请刷新核对后再修改");
  }
}
