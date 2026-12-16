package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("integration")
class TechnicalDataAttachmentLifecycleIntegrationTest extends BomMapperTestBase {
  @Autowired QuoteTechnicalDataPersistenceService persistence;
  @Autowired QuoteTechnicalDataRepository repository;
  @Autowired TechnicalDataTaskRepository tasks;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager manager;
  @TempDir Path root;
  final TechnicalDataActor actor=new TechnicalDataActor(101L,"上传人",Set.of("*:*:*"));
  final TechnicalDataActor other=new TechnicalDataActor(102L,"其他人",Set.of("ROLE_admin","*:*:*"),null,"admin");
  final MutableClock clock=new MutableClock();
  TechnicalDataAttachmentStore store;TechnicalDataAttachmentLifecycle files;long productId,taskId;
  @BeforeEach void setup() {
    store=new TechnicalDataAttachmentStore(root.toString(),new ObjectMapper(),clock);
    files=new TechnicalDataAttachmentLifecycle(store,jdbc,repository,tasks,manager);
    String key="LEASE-"+UUID.randomUUID();long item=System.nanoTime();
    var task=new QuoteTechTask();task.setTaskNo(key);task.setOaFormId(item);task.setOaFormItemId(item);
    task.setOaNo(key);task.setAccountingMonth("2026-11");task.setBusinessUnitType("COMMERCIAL");task.setApplicableOrgCode("210");
    task.setAssigneeUserId(actor.userId());task.setAssigneeName(actor.name());
    taskId=persistence.createTask(task).getId();
    var product=new QuoteTechProduct();product.setTaskId(taskId);product.setOaFormItemId(item);product.setQuoteNo(key);
    product.setAccountingMonth("2026-11");product.setContentSchemaVersion(2);product.setMaterialNo(key);
    product.setSourceFingerprint("a".repeat(64));product.setSourceSnapshotJson("{}");productId=persistence.createProduct(product).getId();
  }
  String stage(int value) {return files.stage(productId,actor.userId(),"原表.xlsx",new byte[]{(byte)value}).sha256();}
  long draft(String hash) {
    var v=new QuoteTechDataVersion();v.setProductId(productId);v.setVersionNo(repository.maxVersionNo(productId)+1);
    v.setContentSchemaVersion(2);
    if(hash.matches("[a-f0-9]{64}")) {
      var row=new TechnicalBomRows.Row(2,"1","MAT","子件","","",java.math.BigDecimal.ONE,"件","采购件","",null,"");
      var bom=new TechnicalBomContent(1,"UPLOAD",new TechnicalBomContent.Scope(1L,"LEASE","2026-11","COMMERCIAL","210","COMMERCIAL","LEASE"),
          new TechnicalBomRows.Product("LEASE","产品","MODEL",""),
          List.of(new TechnicalBomContent.Node(row,"MAT","301","原料","主要材料","件",java.math.BigDecimal.ONE,java.math.BigDecimal.ONE,null)),
          null,new TechnicalBomContent.Upload("原表.xlsx",hash,1,"BOM填写"),"U9_NOT_FOUND",LocalDateTime.now());
      v.setTechnicalBomJson(new TechnicalDataVersionContentCodec(new ObjectMapper().findAndRegisterModules()).technicalBomJson(bom));
    }
    return persistence.createVersion(v).getId();
  }
  @Test void expiryDeletesOnlyUnreferencedNewUploadsAndRetainsLegacyFiles() {
    String pending=stage(1);var legacy=store.save(productId,"旧附件.xlsx",new byte[]{2});
    clock.advance();assertThatThrownBy(()->files.read(productId,pending)).hasMessageContaining("24小时");
    files.cleanupExpired();assertThatThrownBy(()->store.read(productId,pending)).hasMessageContaining("不存在");
    assertThat(files.read(productId,legacy.sha256()).bytes()).containsExactly(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_data_version WHERE product_id=?",Integer.class,productId)).isZero();
  }
  @Test void draftAndFrozenHistoryKeepOriginalFilesAfterReplacementCancellationAndExpiry() {
    String historical=stage(3);long old=draft(historical);
    jdbc.update("UPDATE lp_quote_tech_data_version SET version_status='FROZEN',content_fingerprint=?,reference_snapshot_json='{}',source_facts_json='{}' WHERE id=?","b".repeat(64),old);
    String current=stage(4);draft(current);String abandoned=stage(5);
    assertThat(files.discard(productId,historical,actor)).isFalse();
    assertThat(files.discard(productId,current,actor)).isFalse();
    assertThat(files.discard(productId,abandoned,actor)).isTrue();
    clock.advance();files.cleanupExpired();
    assertThat(files.read(productId,historical).bytes()).containsExactly(3);
    assertThat(files.read(productId,current).bytes()).containsExactly(4);
    assertThat(repository.findVersion(old).orElseThrow().getVersionStatus()).isEqualTo("FROZEN");
  }
  @Test void auxiliaryAndSalaryDetailReferencesProtectTheirFiles() {
    long version=draft("not-an-upload");String auxiliary=stage(6),salary=stage(7);
    jdbc.update("INSERT INTO lp_quote_tech_aux_item(version_id,line_no,sort_seq,subject_code,auxiliary_name,pricing_method,quantity,original_unit,standard_quantity,standard_unit,conversion_factor,reference_unit_price,amount,source_snapshot_json) VALUES(?,1,1,'FILE','辅料','UPLOAD_AMOUNT',1,'件',1,'件',1,1,1,?)",version,"{\"fileSha256\":\""+auxiliary+"\"}");
    jdbc.update("INSERT INTO lp_quote_tech_salary_item(version_id,line_no,sort_seq,process_code,process_name,labor_type,working_hours,original_time_unit,standard_hours,standard_time_unit,conversion_factor,hourly_rate,amount,source_snapshot_json) VALUES(?,1,1,'FILE','工资','DIRECT',1,'HOUR',1,'HOUR',1,1,1,?)",version,"{\"fileSha256\":\""+salary+"\"}");
    clock.advance();files.cleanupExpired();
    assertThat(files.read(productId,auxiliary).bytes()).containsExactly(6);
    assertThat(files.read(productId,salary).bytes()).containsExactly(7);
  }
  @Test void anotherUploaderAndProductCannotBeClearedByThisSession() {
    String hash=stage(8);
    var outside = new TechnicalDataActor(103L, "其他任务", Set.of("technical:data:task:list"));
    assertThatThrownBy(() -> files.discard(productId,hash,outside)).hasMessageContaining("无权");
    assertThatThrownBy(()->files.discard(productId,hash,other)).hasMessageContaining("其他人");
    assertThat(files.read(productId,hash).bytes()).containsExactly(8);
    assertThatThrownBy(()->files.read(productId+100000,hash)).hasMessageContaining("不存在");
    files.stage(productId,other.userId(),"相同原表.xlsx",new byte[]{8});
    assertThat(files.discard(productId,hash,actor)).isFalse();
    assertThat(files.read(productId,hash).bytes()).containsExactly(8);
    assertThat(files.discard(productId,hash,other)).isTrue();
  }
  @Test void cleanupWaitsForSavingProductAndSeesTheCommittedReference() throws Exception {
    String hash=stage(9);clock.advance();
    var locked=new CountDownLatch(1);var finish=new CountDownLatch(1);
    try(var pool=Executors.newFixedThreadPool(2)) {
      var save=pool.submit(()->new TransactionTemplate(manager).execute(status->{
        repository.lockTask(taskId).orElseThrow();repository.lockProduct(productId).orElseThrow();
        draft(hash);locked.countDown();try {if(!finish.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");}
        catch(InterruptedException error){throw new IllegalStateException(error);}return null;
      }));
      assertThat(locked.await(5,TimeUnit.SECONDS)).isTrue();
      var cleanup=pool.submit(files::cleanupExpired);
      try {assertThatThrownBy(()->cleanup.get(200,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);}
      finally {finish.countDown();}
      save.get(5,TimeUnit.SECONDS);cleanup.get(5,TimeUnit.SECONDS);
    }
    assertThat(files.read(productId,hash).bytes()).containsExactly(9);
  }
  static class MutableClock extends Clock {
    Instant now=Instant.parse("2026-11-26T00:00:00Z");void advance(){now=now.plus(Duration.ofHours(25));}
    @Override public ZoneId getZone(){return ZoneOffset.UTC;}@Override public Clock withZone(ZoneId zone){return this;}
    @Override public Instant instant(){return now;}
  }
}
