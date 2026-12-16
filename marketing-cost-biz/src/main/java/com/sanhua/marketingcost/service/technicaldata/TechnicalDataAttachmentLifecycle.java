package com.sanhua.marketingcost.service.technicaldata;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Temporary uploads share the existing attachment store and retain every saved or historical reference. */
@Service
@lombok.extern.slf4j.Slf4j
public class TechnicalDataAttachmentLifecycle {
  private final TechnicalDataAttachmentStore files;
  private final JdbcTemplate jdbc;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TransactionTemplate writes;
  @Value("${quote.technical-data.attachment-cleanup-enabled:true}") private boolean cleanupEnabled=true;
  public TechnicalDataAttachmentLifecycle(TechnicalDataAttachmentStore files,JdbcTemplate jdbc,
      QuoteTechnicalDataRepository repository,TechnicalDataTaskRepository tasks,PlatformTransactionManager transactions) {
    this.files=files;this.jdbc=jdbc;this.repository=repository;this.tasks=tasks;
    writes=new TransactionTemplate(transactions);writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    // The lookup before waiting on the product lock must not freeze an older reference snapshot.
    writes.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }
  public TechnicalDataAttachmentStore.StoredFile stage(Long productId,Long actorId,String name,byte[] bytes) {
    return files.stage(productId,actorId,name,bytes);
  }
  public TechnicalDataAttachmentStore.StoredFile read(Long productId,String hash) {
    if(files.expired(files.lease(productId,hash)) && !referenced(productId,hash))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST,"临时附件已超过24小时，请重新上传；已保存原表仍可下载");
    return files.read(productId,hash);
  }
  boolean referenced(Long productId,String hash) {
    if(hash==null || !hash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("补录文件标识无效");
    String pattern="%"+hash+"%";
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_quote_tech_data_version v WHERE v.product_id=? AND
          (v.technical_bom_json LIKE ? OR v.reference_snapshot_json LIKE ? OR v.source_facts_json LIKE ?
           OR EXISTS(SELECT 1 FROM lp_quote_tech_aux_item a WHERE a.version_id=v.id AND a.source_snapshot_json LIKE ?)
           OR EXISTS(SELECT 1 FROM lp_quote_tech_salary_item s WHERE s.version_id=v.id AND s.source_snapshot_json LIKE ?)))
        """,Boolean.class,productId,pattern,pattern,pattern,pattern,pattern));
  }
  @Transactional(propagation=Propagation.NOT_SUPPORTED)
  public boolean discard(Long productId,String hash,TechnicalDataActor actor) {
    return Boolean.TRUE.equals(writes.execute(status->{
      var product=repository.findProduct(productId).orElseThrow(()->new IllegalArgumentException("补录产品不存在"));
      var task=repository.lockTask(product.getTaskId()).orElseThrow();repository.lockProduct(productId).orElseThrow();
      if(actor==null || !actor.canReadTask(task,tasks.findModules(productId)))
        throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN,"无权清理此产品的临时附件");
      return files.discard(productId,hash,actor.userId(),()->referenced(productId,hash));
    }));
  }
  /** 替换草稿的事务真正提交后再检查历史引用，回滚时原附件保持可用。 */
  void retireAfterCommit(Long productId, String hash, Long owner) {
    org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
        new org.springframework.transaction.support.TransactionSynchronization() {
          @Override public void afterCommit() {
            try {
              writes.executeWithoutResult(status -> {
                var product = repository.findProduct(productId).orElseThrow();
                repository.lockTask(product.getTaskId()).orElseThrow();
                repository.lockProduct(productId).orElseThrow();
                var lease = files.lease(productId, hash);
                if (lease != null && lease.owners().contains(owner))
                  files.discard(productId, hash, owner, () -> referenced(productId, hash));
              });
            } catch (RuntimeException error) {
              log.warn("BOM 已保存，旧附件待过期清理 product={}", productId, error);
            }
          }
        });
  }

  @Scheduled(fixedDelayString="${quote.technical-data.attachment-cleanup-delay-ms:3600000}",initialDelayString="${quote.technical-data.attachment-cleanup-initial-ms:300000}")
  public void cleanupExpired() {
    if(!cleanupEnabled) return;
    for(var lease:files.expired()) {
      try {
        writes.executeWithoutResult(status->{
          repository.findProduct(lease.productId()).ifPresent(product->{
            repository.lockTask(product.getTaskId()).orElseThrow();repository.lockProduct(product.getId()).orElseThrow();
          });
          files.discard(lease.productId(),lease.sha256(),null,()->referenced(lease.productId(),lease.sha256()));
        });
      } catch(RuntimeException error) {log.warn("temporary attachment cleanup retained file: product={} sha={}",lease.productId(),lease.sha256(),error);}
    }
  }
}
