package com.sanhua.marketingcost.integration.oa.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class OaPersonDirectorySyncSchedulerTest {
  private final OaPersonDirectoryProperties properties = new OaPersonDirectoryProperties();
  private final OaPersonDirectoryService service = mock(OaPersonDirectoryService.class);
  private final OaPersonDirectorySyncScheduler scheduler =
      new OaPersonDirectorySyncScheduler(properties, service);

  @Test
  void twoWindowsCannotStartTwoJobsAndFailedJobCanBeRetried() throws Exception {
    assertThatThrownBy(() -> scheduler.start(List.of("02"))).isInstanceOf(IllegalStateException.class);
    properties.setEnabled(true);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(service.add(eq(List.of("02")), any())).thenAnswer(invocation -> {
      java.util.function.BiConsumer<Integer, Integer> progress = invocation.getArgument(1);
      progress.accept(1, 3);
      entered.countDown();
      if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("同步测试等待超时");
      throw new OaPersonDirectoryException("sensitive data");
    }).thenReturn(new OaPersonDirectoryRepository.SyncResult("batch", 3, 2, List.of()));
    var first = scheduler.start(List.of("02"));
    try {
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(scheduler.status().completed()).isEqualTo(1);
      assertThat(scheduler.status().total()).isEqualTo(3);
      assertThatThrownBy(() -> scheduler.start(List.of("03"))).isInstanceOf(IllegalStateException.class);
      scheduler.scheduledSync();
      verify(service, never()).synchronize();
    } finally {
      release.countDown();
    }
    awaitCompletion();
    assertThat(scheduler.status().phase()).isEqualTo("FAILED");
    assertThat(scheduler.status().message()).doesNotContain("sensitive");
    assertThat(scheduler.start(List.of("02")).jobId()).isNotEqualTo(first.jobId());
    awaitCompletion();
    assertThat(scheduler.status().phase()).isEqualTo("SUCCESS");
    assertThat(scheduler.status().selectable()).isEqualTo(2);
  }

  private void awaitCompletion() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while ("RUNNING".equals(scheduler.status().phase()) && System.nanoTime() < deadline)
      Thread.sleep(10);
  }

  @Test
  void startupSyncAndDailySyncDoNotOverlap() throws Exception {
    properties.setEnabled(true);
    properties.setRunAtStartup(true);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(service.synchronize()).thenAnswer(invocation -> {
      entered.countDown();
      if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("同步测试等待超时");
      return new OaPersonDirectoryRepository.SyncResult("batch", 1, 1, List.of());
    });
    try {
      scheduler.synchronizeOnStartup();
      org.assertj.core.api.Assertions.assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      scheduler.scheduledSync();
      verify(service, times(1)).synchronize();
    } finally {
      release.countDown();
    }
  }

  @Test
  void failedSyncAllowsNextScheduledAttempt() {
    properties.setEnabled(true);
    when(service.synchronize()).thenThrow(new OaPersonDirectoryException("test unavailable"))
        .thenReturn(new OaPersonDirectoryRepository.SyncResult("batch", 1, 1, List.of()));
    scheduler.scheduledSync();
    scheduler.scheduledSync();
    verify(service, times(2)).synchronize();
  }

  @Test
  void explicitDisablePreventsBothTriggers() {
    properties.setEnabled(false);
    properties.setRunAtStartup(true);
    scheduler.synchronizeOnStartup();
    scheduler.scheduledSync();
    verify(service, never()).synchronize();
  }
}
