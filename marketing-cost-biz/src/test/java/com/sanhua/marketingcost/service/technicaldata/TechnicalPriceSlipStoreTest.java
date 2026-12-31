package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.sanhua.marketingcost.service.technicaldata.TechnicalDataSalaryPdfStoreTest.pdf;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TechnicalPriceSlipStoreTest {
  @TempDir Path root;

  private TechnicalPriceSlipStore store() {
    return new TechnicalPriceSlipStore(root.toString(), new ObjectMapper());
  }

  @Test void keepsDistinctPdfsEvenWithTheSameNameAndDeduplicatesRetriesInOneProduct() throws Exception {
    var store = store();
    byte[] a = pdf(1), b = pdf(2);
    assertThat(store.list(318, 1, null)).isEmpty();
    assertThat(root.resolve("price-slips")).doesNotExist();
    var first = store.append(318, "../报价/批单.PDF", a, 10, 10, 2);
    var other = store.append(318, "C:\\folder\\批单.PDF", b, 10, 10, 2);
    assertThat(first.fileName()).isEqualTo("批单.PDF");
    assertThat(other.fileName()).isEqualTo(first.fileName());
    assertThat(store.append(318, "重复件.pdf", a, 10, 10, 4)).isEqualTo(first);
    var restarted = store();
    assertThat(restarted.list(318, 2, null)).containsExactlyInAnyOrder(first, other);
    assertThat(restarted.read(318, first).bytes()).isEqualTo(a);
    assertThat(restarted.read(318, other).bytes()).isEqualTo(b);
    assertThat(restarted.list(319, 2, null)).isEmpty();
    assertThatThrownBy(() -> restarted.read(319, first)).isInstanceOf(IllegalStateException.class);
    assertThat(restarted.append(319, "本品批单.pdf", a, 20, 20, 1).fileName()).isEqualTo("本品批单.pdf");
  }

  @Test void additionsAfterReturnStayOutOfThePreviousSubmission() throws Exception {
    var store = store();
    var first = store.append(318, "初次.pdf", pdf(1), 10, 10, 2);
    var later = store.append(318, "退回后补充.pdf", pdf(2), 10, 10, 4);
    assertThat(store.list(318, 1, null)).isEmpty();
    assertThat(store.list(318, 2, null)).containsExactly(first);
    assertThat(store.list(318, 4, null)).containsExactlyInAnyOrder(first, later);
  }

  @Test void submissionsWithoutPricesKeepOnlyTheOwnersFilesIncludingAdminUploads() throws Exception {
    var store = store();
    var own = store.append(318, "办理人.pdf", pdf(1), 10, 10, 2);
    var onBehalf = store.append(318, "管理员代传.pdf", pdf(2), 1, 10, 2);
    var other = store.append(318, "他人.pdf", pdf(3), 20, 20, 2);
    assertThat(store.list(318, 2, 10L)).containsExactlyInAnyOrder(own, onBehalf);
    assertThat(store.list(318, 2, 20L)).containsExactly(other);
    assertThat(store.list(318, 1, 10L)).isEmpty();
  }

  @Test void rejectsInvalidOrEncryptedPdfsWithoutLosingGoodFiles() throws Exception {
    var store = store();
    var first = store.append(318, "有效.pdf", pdf(1), 10, 10, 1);
    assertThatThrownBy(() -> store.append(318, "无效.xlsx", pdf(1), 10, 10, 1)).hasMessageContaining("PDF");
    assertThatThrownBy(() -> store.append(318, "空.pdf", new byte[0], 10, 10, 1)).hasMessageContaining("不能为空");
    assertThatThrownBy(() -> store.append(318, "大.pdf", new byte[TechnicalPdf.MAX_BYTES + 1], 10, 10, 1)).hasMessageContaining("10MB");
    assertThatThrownBy(() -> store.append(318, "假.pdf", "test".getBytes(), 10, 10, 1)).hasMessageContaining("有效的PDF");
    assertThatThrownBy(() -> store.append(318, "坏.pdf", "%PDF-broken".getBytes(), 10, 10, 1)).hasMessageContaining("无法读取");
    assertThatThrownBy(() -> store.append(318, "无页面.pdf", pdf(0), 10, 10, 1)).hasMessageContaining("包含页面");
    try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
      doc.addPage(new PDPage());
      doc.protect(new StandardProtectionPolicy("owner", "reader", new AccessPermission()));
      doc.save(out);
      assertThatThrownBy(() -> store.append(318, "加密.pdf", out.toByteArray(), 10, 10, 1)).hasMessageContaining("加密");
    }
    assertThat(store.list(318, 1, null)).containsExactly(first);
  }

  @Test void downloadChecksBytesAndIgnoresIncompleteUploads() throws Exception {
    var store = store();
    var first = store.append(318, "批单.pdf", pdf(1), 10, 10, 1);
    Path dir = root.resolve("price-slips/318");
    Files.createDirectory(dir.resolve(".upload-interrupted"));
    assertThat(store.list(318, 1, null)).containsExactly(first);
    Files.write(dir.resolve(first.sha256()).resolve("content.pdf"), pdf(2));
    assertThatThrownBy(() -> store.read(318, first)).hasMessageContaining("校验失败");
  }
}
