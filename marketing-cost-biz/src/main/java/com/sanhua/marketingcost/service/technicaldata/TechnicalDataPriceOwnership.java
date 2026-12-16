package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceOwner;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirement;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceIdentity;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 价格清单项与整产品分派共用原 PRICE 模块，只有料号占用需要单独加锁。 */
@Repository
public class TechnicalDataPriceOwnership {
  private final JdbcTemplate jdbc;
  @org.springframework.beans.factory.annotation.Autowired private QuoteTechnicalDataRepository repository;
  @org.springframework.beans.factory.annotation.Autowired private TechnicalDataOaWorkflowRepository workflows;
  @org.springframework.beans.factory.annotation.Autowired private OaMessageCodec json;

  public TechnicalDataPriceOwnership(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public TechnicalDataPriceOwner find(String material) {
    return find(material,false);
  }

  TechnicalDataPriceOwner lockedSource(String key,String org,String bu,String unit,String currency) {
    return find(TechnicalDataPriceIdentity.effective(key,org,bu,unit,currency),true);
  }

  private TechnicalDataPriceOwner find(String material,boolean locked) {
    var rows = jdbc.query("""
        SELECT c.material_code,c.owner_module_id,m.product_id,p.task_id,m.assignee_name,m.module_status,
          t.task_status,m.current_version_id,c.organization_code,c.business_unit_type,c.price_unit,c.currency,p.material_no
        FROM lp_quote_tech_price_claim c JOIN lp_quote_tech_module m ON m.id=c.owner_module_id
        JOIN lp_quote_tech_product p ON p.id=m.product_id JOIN lp_quote_tech_task t ON t.id=p.task_id
        WHERE c.material_code=?
        """ + (locked ? " FOR SHARE" : ""), (r,n) -> new TechnicalDataPriceOwner(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),
            r.getString(6),r.getString(7),r.getObject(8,Long.class),r.getString(9),r.getString(10),r.getString(11),r.getString(12),r.getString(13)), material);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  public TechnicalDataPriceOwner source(String key,String org,String bu,String unit,String currency) {
    var selected=find(TechnicalDataPriceIdentity.effective(key,org,bu,unit,currency));
    if (selected!=null) return selected;
    var legacy=find(key);
    return matches(legacy,org,bu,unit,currency) ? legacy : null;
  }

  private static boolean matches(TechnicalDataPriceOwner owner,String org,String bu,String unit,String currency) {
    return owner!=null && Objects.equals(owner.organizationCode(),org) && Objects.equals(owner.businessUnit(),bu)
        && Objects.equals(owner.unit(),unit) && Objects.equals(owner.currency(),currency);
  }

  @Transactional(propagation=Propagation.MANDATORY)
  public void require(long moduleId,String bu,List<TechnicalDataPriceRequirement> requirements) {
    long product=jdbc.queryForObject("SELECT product_id FROM lp_quote_tech_module WHERE id=? AND module_type='PRICE'",Long.class,moduleId);
    for (var row:requirements.stream().filter(TechnicalDataPriceRequirement::requiresEntry)
        .sorted(java.util.Comparator.comparing(r -> r.claimKey(bu))).toList()) {
      reserve(TechnicalDataPriceIdentity.personal(product,row.claimKey(bu),row.organizationCode(),bu,row.unit(),row.currency()),
          moduleId,row.organizationCode(),bu,row.unit(),row.currency());
    }
  }

  private void reserve(String key,long module,String org,String bu,String unit,String currency) {
    jdbc.update("""
        INSERT INTO lp_quote_tech_price_claim(material_code,owner_module_id,organization_code,business_unit_type,price_unit,currency)
        VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE owner_module_id=lp_quote_tech_price_claim.owner_module_id
        """,key,module,org,bu,unit,currency);
  }

  public TechnicalDataPriceOwner personal(long product,PriceItem row,String bu) {
    return personal(product, row.claimKey(bu), row.organizationCode(), bu, row.unit(), row.currency());
  }

  TechnicalDataPriceOwner forRequirement(long product, TechnicalDataPriceRequirement row, String bu) {
    return row.requiresEntry()
        ? personal(product, row.claimKey(bu), row.organizationCode(), bu, row.unit(), row.currency())
        : find(row.claimKey(bu));
  }

  private TechnicalDataPriceOwner personal(long product, String key, String org, String bu, String unit, String currency) {
    var owner = find(TechnicalDataPriceIdentity.personal(product, key, org, bu, unit, currency));
    if (owner == null) owner = find(key);
    return matches(owner, org, bu, unit, currency) && Objects.equals(product, owner.productId()) ? owner : null;
  }

  boolean confirmed(TechnicalDataPriceOwner source) {
    if (source==null || !TechnicalDataSubmissionState.submitted(source.moduleStatus())) return false;
    var product=repository.findProduct(source.productId()).orElseThrow();
    var task=repository.findTask(source.taskId()).orElseThrow();
    if (product.getEffectiveVersionId()==null || !Integer.valueOf(1).equals(product.getActiveFlag())
        || !Integer.valueOf(1).equals(task.getActiveFlag()) || !TechnicalDataSubmissionState.submitted(task.getTaskStatus())) return false;
    if (TechnicalDataAdminDirectSave.isPublished(task)) return true;
    if (task.getOaFlowId()==null) return false;
    var flow=workflows.findFlow(task.getOaFlowId());
    return flow!=null && flow.financeReady() && flow.confirmedFingerprint()!=null
        && flow.confirmedFingerprint().equals(json.canonicalHash(workflows.submissionBasis(flow.id())));
  }

  /** Serialize independent approvals by the actual pricing scope. Old unsubmitted claims never win. */
  @Transactional(propagation=Propagation.MANDATORY)
  public long accept(TechnicalDataPriceOwner incoming,PriceItem row,String bu) {
    String key=row.claimKey(bu);
    var legacy=find(key);
    boolean prior=matches(legacy,row.organizationCode(),bu,row.unit(),row.currency()) && confirmed(legacy)
        && usable(legacy,row);
    String scope=TechnicalDataPriceIdentity.effective(key,row.organizationCode(),bu,row.unit(),row.currency());
    long proposal=prior ? legacy.moduleId() : incoming.moduleId();
    var observed=find(scope);
    reserve(scope,proposal,row.organizationCode(),bu,row.unit(),row.currency());
    if (observed!=null && observed.moduleId()!=proposal && (!confirmed(observed) || !usable(observed,row))) {
      // Only replace the stale pointer observed before taking the unique scope lock.
      jdbc.update("UPDATE lp_quote_tech_price_claim SET owner_module_id=? WHERE material_code=? AND owner_module_id=?",
          proposal,scope,observed.moduleId());
    }
    return jdbc.queryForObject("SELECT owner_module_id FROM lp_quote_tech_price_claim WHERE material_code=? FOR UPDATE",Long.class,scope);
  }

  private boolean usable(TechnicalDataPriceOwner owner,PriceItem row) {
    if (owner.versionId()==null) return false;
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_price_fixed_item WHERE technical_version_id=? AND material_code=?
          AND (material_code<>'' OR spec_model=?) AND unit=? AND technical_publication_status='AVAILABLE')
          OR EXISTS(SELECT 1 FROM lp_price_linked_item WHERE technical_version_id=? AND material_code=?
          AND (material_code<>'' OR spec_model=?) AND unit=? AND source_upload_batch_id IS NOT NULL AND technical_publication_status='AVAILABLE' AND deleted=0)
        """,Boolean.class,owner.versionId(),row.materialNo(),row.specification(),owner.unit(),owner.versionId(),row.materialNo(),row.specification(),owner.unit()));
  }
}
