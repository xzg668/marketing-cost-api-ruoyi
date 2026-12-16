package com.sanhua.marketingcost.integration.oa.directory;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class OaPersonDirectorySyncScheduler {
  private static final Logger log = LoggerFactory.getLogger(OaPersonDirectorySyncScheduler.class);

  public record Status(String jobId, String trigger, String phase, String message,
      int completed, int total, int selectable) {}

  private final OaPersonDirectoryProperties properties;
  private final OaPersonDirectoryService service;
  private volatile Status status = new Status("", "", "IDLE", "", 0, 0, 0);

  public OaPersonDirectorySyncScheduler(
      OaPersonDirectoryProperties properties, OaPersonDirectoryService service) {
    this.properties = properties;
    this.service = service;
  }

  public Status status() { return status; }

  public Status start(List<String> departmentIds) {
    var ids = List.copyOf(departmentIds);
    if (!properties.isEnabled()) throw new IllegalStateException("当前环境未启用 OA 人员同步");
    var job = begin("manual");
    if (job == null) throw new IllegalStateException("已有同步任务正在进行，请稍后刷新");
    Thread.ofVirtual().name("oa-person-directory-manual-sync").start(() -> execute(job, ids));
    return job;
  }

  @Scheduled(
      cron = "${integration.oa-person-directory.cron:0 15 2 * * *}",
      zone = "${integration.oa-person-directory.zone:Asia/Shanghai}")
  public void scheduledSync() {
    var job = begin("daily");
    if (job != null) execute(job, List.of());
  }

  @EventListener(ApplicationReadyEvent.class)
  public void synchronizeOnStartup() {
    if (!properties.isRunAtStartup()) return;
    var job = begin("startup");
    if (job != null) Thread.ofVirtual().name("oa-person-directory-startup-sync")
        .start(() -> execute(job, List.of()));
  }

  private synchronized Status begin(String trigger) {
    if (!properties.isEnabled() || status.phase().equals("RUNNING")) return null;
    status = new Status(UUID.randomUUID().toString(), trigger, "RUNNING", "正在读取 OA 组织和人员", 0, 0, 0);
    return status;
  }

  private void execute(Status job, List<String> ids) {
    try {
      var result = "manual".equals(job.trigger()) ? service.add(ids, (done, total) ->
          status = new Status(job.jobId(), job.trigger(), "RUNNING",
              done == total ? "正在保存同步范围和人员" : "正在同步人员资料", done, total, 0))
          : service.synchronize();
      log.info("OA person directory synchronized: trigger={}, batchId={}, total={}, selectable={}, missingDepartmentCount={}",
          job.trigger(), result.batchId(), result.totalPeople(), result.selectablePeople(),
          result.missingDepartments().size());
      status = new Status(job.jobId(), job.trigger(), "SUCCESS", "同步完成",
          result.totalPeople(), result.totalPeople(), result.selectablePeople());
    } catch (RuntimeException exception) {
      log.error("OA person directory synchronization failed: trigger={}, reason={}",
          job.trigger(), exception.getClass().getSimpleName());
      String message = exception instanceof OaPersonDirectoryService.AlreadyIncluded ? exception.getMessage()
          : "同步失败，已保留原范围和人员名单。请刷新组织架构后重试。";
      status = new Status(job.jobId(), job.trigger(), "FAILED", message, 0, 0, 0);
    }
  }
}
