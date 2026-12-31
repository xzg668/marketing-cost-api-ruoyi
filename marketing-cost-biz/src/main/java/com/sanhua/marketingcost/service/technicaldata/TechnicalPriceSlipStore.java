package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 每个补录产品独立追加批单。原名仅用于显示和下载，同名不同内容可共存。 */
@Component
public class TechnicalPriceSlipStore {
  private final Path root;
  private final ObjectMapper json;

  public TechnicalPriceSlipStore(@Value("${quote.technical-data.attachments-root:./data/technical-data}") String root,
      ObjectMapper json) {
    this.root = Path.of(root).toAbsolutePath().normalize().resolve("price-slips");
    this.json = json;
  }

  public record Document(String fileName, String sha256, long size, String uploadedAt) {}
  private record Entry(Document document, long uploadedBy, long ownerId, int firstVersionNo) {}

  List<Document> list(long productId, int visibleVersionNo, Long submitter) {
    Path directory = directory(productId);
    if (Files.notExists(directory)) return List.of();
    var documents = new ArrayList<Document>();
    try (var paths = Files.list(directory)) {
      for (var path : paths.filter(p -> p.getFileName().toString().matches("[a-f0-9]{64}")).toList()) {
        Entry entry = metadata(path);
        if (entry.firstVersionNo() <= visibleVersionNo && (submitter == null || entry.ownerId() == submitter))
          documents.add(entry.document());
      }
    } catch (IOException error) {
      throw new IllegalStateException("价格批单列表读取失败，请重试", error);
    }
    documents.sort(Comparator.comparing(Document::uploadedAt).thenComparing(Document::fileName)
        .thenComparing(Document::sha256));
    return List.copyOf(documents);
  }

  /** 调用方持有产品行锁。先写完一份批单再发布，读取列表不会看见半份文件。 */
  Document append(long productId, String fileName, byte[] bytes, long actorId, long ownerId, int firstVersionNo) {
    String name = safeName(fileName);
    TechnicalPdf.validate(bytes, "价格批单");
    String hash = TechnicalDataAttachmentStore.sha256(bytes);
    Path parent = directory(productId);
    Path target = parent.resolve(hash);
    try {
      if (Files.exists(target)) {
        var previous = metadata(target).document();
        read(productId, previous);
        return previous;
      }
      var document = new Document(name, hash, bytes.length, CostPricingPeriodUtils.businessTimestamp(Instant.now()));
      Files.createDirectories(parent);
      Path temp = Files.createTempDirectory(parent, ".upload-");
      try {
        Files.write(temp.resolve("content.pdf"), bytes);
        json.writeValue(temp.resolve("metadata.json").toFile(), new Entry(document, actorId, ownerId, firstVersionNo));
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException error) {
        Files.deleteIfExists(temp.resolve("metadata.json"));
        Files.deleteIfExists(temp.resolve("content.pdf"));
        Files.deleteIfExists(temp);
        throw error;
      }
      return document;
    } catch (IOException error) {
      throw new IllegalStateException("价格批单保存失败，请检查附件目录", error);
    }
  }

  TechnicalDataAttachmentStore.StoredFile read(long productId, Document document) {
    try {
      byte[] bytes = Files.readAllBytes(directory(productId).resolve(document.sha256()).resolve("content.pdf"));
      if (bytes.length != document.size() || !TechnicalDataAttachmentStore.sha256(bytes).equals(document.sha256()))
        throw new IllegalStateException("价格批单校验失败，请联系管理员");
      return new TechnicalDataAttachmentStore.StoredFile(document.fileName(), document.sha256(), bytes);
    } catch (IOException error) {
      throw new IllegalStateException("价格批单不存在或无法读取", error);
    }
  }

  private Entry metadata(Path path) throws IOException {
    var entry = json.readValue(path.resolve("metadata.json").toFile(), Entry.class);
    if (!path.getFileName().toString().equals(entry.document().sha256()) || entry.firstVersionNo() <= 0)
      throw new IllegalStateException("价格批单信息校验失败");
    return entry;
  }

  private Path directory(long productId) {
    if (productId <= 0) throw new IllegalArgumentException("补录产品标识无效");
    return root.resolve(Long.toString(productId));
  }

  private static String safeName(String fileName) {
    String name = fileName == null ? "" : fileName.replace('\\', '/');
    name = name.substring(name.lastIndexOf('/') + 1).strip().replaceAll("[:*?\"<>|\\p{Cntrl}]", "_");
    if (name.length() <= 4 || !name.toLowerCase(Locale.ROOT).endsWith(".pdf"))
      throw new IllegalArgumentException("请选择 PDF 格式的价格批单");
    return name;
  }
}
