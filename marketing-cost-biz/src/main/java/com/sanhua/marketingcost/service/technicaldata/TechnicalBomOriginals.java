package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.Upload;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 原件属于报价产品行。只查文件引用，不读取技术草稿明细，也不重新匹配物料。 */
@Service
public class TechnicalBomOriginals {
  static final String EVENT = "BOM_ORIGINAL";
  private final NamedParameterJdbcTemplate jdbc;
  private final TechnicalDataAuditLogService audit;
  private final TechnicalDataAttachmentLifecycle files;
  private final OaMessageCodec json;

  public TechnicalBomOriginals(JdbcTemplate jdbc, TechnicalDataAuditLogService audit,
      TechnicalDataAttachmentLifecycle files, OaMessageCodec json) {
    this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    this.audit = audit;
    this.files = files;
    this.json = json;
  }

  /** 与草稿共用事务。第一次替换旧版草稿时一并留存原引用，同表修改零件不重复登记。 */
  void saved(QuoteTechTask task, QuoteTechProduct product, Upload before, Upload after, TechnicalDataActor actor) {
    if (Objects.equals(before == null ? null : before.sha256(), after == null ? null : after.sha256())) return;
    audit.record(task, product, product.getId(), EVENT, metadata(before), metadata(after), "BOM 上传原表", actor, null);
    if (before != null) files.retainAfterCommit(product.getId(), before.sha256());
    if (after != null) files.retainAfterCommit(product.getId(), after.sha256());
  }

  private String metadata(Upload upload) {
    return upload == null ? null : json.write(Map.of("fileName", upload.fileName(), "sha256", upload.sha256()));
  }

  public record Original(long itemId, long productId, String accountingMonth, String fileName,
      String sha256, String status, boolean current, String changedAt) {}

  // 旧版本直接从快照取引用。当前版本优先于历史版本，最后补上同一草稿内曾被替换的文件。
  private static final String QUERY = """
      WITH products AS (
        SELECT p.id product_id,p.oa_form_item_id item_id,p.task_id,t.oa_form_id,t.business_unit_type,
               p.accounting_month, IF(t.active_flag=1 AND p.active_flag=1,m.current_version_id,NULL) current_id
          FROM lp_quote_tech_product p JOIN lp_quote_tech_task t ON t.id=p.task_id
          JOIN oa_form_item i ON i.id=p.oa_form_item_id AND i.oa_form_id=t.oa_form_id AND i.deleted=0
          JOIN oa_form f ON f.id=i.oa_form_id AND f.deleted=0
            AND CAST(f.business_unit_type AS BINARY)=CAST(t.business_unit_type AS BINARY)
          LEFT JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.module_type='DRAWING_BOM'
         WHERE p.oa_form_item_id IN (:items)
      )
      SELECT p.*,v.id <=> p.current_id is_current, v.version_status, v.updated_at changed_at, v.id seq,
             JSON_UNQUOTE(JSON_EXTRACT(v.technical_bom_json,'$.upload.fileName')) file_name,
             JSON_UNQUOTE(JSON_EXTRACT(v.technical_bom_json,'$.upload.sha256')) sha, NULL old_file, NULL new_file
        FROM products p JOIN lp_quote_tech_data_version v ON v.product_id=p.product_id
       WHERE JSON_EXTRACT(v.technical_bom_json,'$.upload.sha256') IS NOT NULL
      UNION ALL
      SELECT p.*,0,'REPLACED',l.changed_at,l.id,NULL,NULL,l.before_value,l.after_value
        FROM products p JOIN lp_business_change_log l
          ON l.biz_id=p.task_id AND l.biz_detail_id=p.product_id AND l.oa_form_item_id=p.item_id
       WHERE l.biz_domain=:domain AND l.field_name=:event
       ORDER BY is_current DESC,version_status='REPLACED',changed_at DESC,seq DESC
      """;

  @Transactional(readOnly = true)
  public List<Original> list(List<Long> itemIds, TechnicalDataActor actor) {
    if (actor.userId() == null || !actor.canViewSupplementOverview())
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "无权查看报价产品的 BOM 原表");
    if (itemIds.isEmpty() || itemIds.size() > 200) throw new IllegalArgumentException("请选择 1 至 200 个报价产品");
    var visible = new HashMap<Long, Boolean>();
    var originals = new LinkedHashMap<String, Original>();
    jdbc.query(QUERY, Map.of("items", itemIds, "domain", TechnicalDataAuditLogService.DOMAIN, "event", EVENT), rs -> {
      var task = new QuoteTechTask();
      task.setId(rs.getLong("task_id"));
      task.setOaFormId(rs.getLong("oa_form_id"));
      task.setBusinessUnitType(rs.getString("business_unit_type"));
      if (!visible.computeIfAbsent(task.getId(), id -> actor.canCoordinateTask(task))) return;
      long item = rs.getLong("item_id"), product = rs.getLong("product_id");
      var month = rs.getString("accounting_month");
      var changed = rs.getString("changed_at");
      var status = rs.getString("version_status");
      if ("REPLACED".equals(status)) {
        for (var field : List.of("new_file", "old_file")) {
          var raw = rs.getString(field);
          if (raw == null) continue;
          var upload = json.read(raw);
          String sha = upload.path("sha256").asText();
          originals.putIfAbsent(product + ":" + sha, new Original(item, product, month,
              upload.path("fileName").asText(), sha, status, false, changed));
        }
      } else {
        String sha = rs.getString("sha");
        originals.putIfAbsent(product + ":" + sha, new Original(item, product, month, rs.getString("file_name"),
            sha, status, rs.getBoolean("is_current"), changed));
      }
    });
    return List.copyOf(originals.values());
  }

  @Transactional(readOnly = true)
  public TechnicalDataAttachmentStore.StoredFile download(Long itemId, long productId, String sha, TechnicalDataActor actor) {
    if (list(List.of(itemId), actor).stream().noneMatch(f -> f.productId() == productId && f.sha256().equals(sha)))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.PRODUCT_NOT_FOUND, "未找到可下载的 BOM 原表");
    try {
      return files.read(productId, sha);
    } catch (IllegalStateException error) {
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.PERSISTENCE_CONFLICT, error.getMessage());
    }
  }
}
