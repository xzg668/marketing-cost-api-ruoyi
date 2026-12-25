package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 产品范围内按内容摘要保留原表，退回重传生成新文件，不覆盖已送审附件。 */
@Component
public class TechnicalDataAttachmentStore {
  private final Path root;
  private final ObjectMapper json;
  private final java.time.Clock clock;

  @org.springframework.beans.factory.annotation.Autowired
  public TechnicalDataAttachmentStore(@Value("${quote.technical-data.attachments-root:./data/technical-data}") String root,
      ObjectMapper json) {
    this(root,json,java.time.Clock.systemUTC());
  }

  TechnicalDataAttachmentStore(String root,ObjectMapper json,java.time.Clock clock) {
    this.root = Path.of(root).toAbsolutePath().normalize(); this.json = json;this.clock=clock;
  }

  public synchronized StoredFile save(Long productId, String fileName, byte[] bytes) {
    String hash = sha256(bytes);
    Path directory = directory(productId, hash);
    String name = Path.of(fileName.replace('\\', '/')).getFileName().toString();
    try {
      Files.createDirectories(directory);
      if (!Files.exists(directory.resolve("metadata.json"))) {
        // 未发布的中间文件不对外读取；完整写入内容后再发布元数据。
        Files.write(directory.resolve("content.xlsx"), bytes);
        Files.writeString(directory.resolve("metadata.json"), json.writeValueAsString(new Metadata(name, hash, bytes.length)), StandardOpenOption.CREATE_NEW);
      }
      return read(productId, hash);
    } catch (IOException exception) { throw new IllegalStateException("补录原表保存失败，请检查附件目录", exception); }
  }

  public StoredFile read(Long productId, String hash) {
    Path directory = directory(productId, hash);
    try {
      var metadata = json.readValue(Files.readString(directory.resolve("metadata.json")), Metadata.class);
      byte[] bytes = Files.readAllBytes(directory.resolve("content.xlsx"));
      if (!Objects.equals(metadata.sha256(), hash) || metadata.size() != bytes.length
          || !Objects.equals(sha256(bytes), hash)) throw new IllegalStateException("补录原表校验失败，请联系管理员核实文件");
      return new StoredFile(metadata.fileName(), hash, bytes);
    } catch (IOException exception) { throw new IllegalStateException("补录原表不存在或无法读取，请核实附件存储", exception); }
  }

  /** Only newly staged files have a lease; pre-existing attachments remain permanently protected. */
  public synchronized StoredFile stage(Long productId,Long actorId,String name,byte[] bytes) {
    return withUploadLock(productId,()->stageFile(productId,actorId,name,bytes));
  }
  private StoredFile stageFile(Long productId,Long actorId,String name,byte[] bytes) {
    if(actorId==null || actorId<=0) throw new IllegalArgumentException("临时附件缺少上传人");
    String hash=sha256(bytes);Path dir=directory(productId,hash);var lease=lease(productId,hash);
    if(lease==null && Files.exists(dir.resolve("metadata.json"))) return read(productId,hash);
    var owners=new java.util.HashSet<Long>(lease==null?java.util.Set.of():lease.owners());owners.add(actorId);
    writeLease(productId,hash,new Lease(productId,hash,java.util.Set.copyOf(owners),clock.instant().plus(java.time.Duration.ofHours(24)).toEpochMilli()));
    return save(productId,name,bytes);
  }

  public record Lease(Long productId,String sha256,java.util.Set<Long> owners,long expiresAt) {}
  synchronized Lease lease(Long productId,String hash) {
    Path path=directory(productId,hash).resolve("temporary.json");
    if(!Files.exists(path)) return null;
    try {
      var lease=json.readValue(Files.readAllBytes(path),Lease.class);
      if(!productId.equals(lease.productId()) || !hash.equals(lease.sha256()) || lease.owners()==null)
        throw new IllegalStateException("临时附件归属信息无效");
      return lease;
    } catch(IOException error) {throw new IllegalStateException("临时附件信息读取失败",error);}
  }
  boolean expired(Lease lease) {return lease!=null && lease.expiresAt()<=clock.instant().toEpochMilli();}
  java.util.List<Lease> expired() {
    if(!Files.isDirectory(root)) return java.util.List.of();
    var found=new java.util.ArrayList<Lease>();
    try(var products=Files.list(root)) {
      for(Path product:products.filter(p->p.getFileName().toString().matches("[1-9][0-9]*") && Files.isDirectory(p,java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList()) {
        try(var hashes=Files.list(product)) {
          for(Path hash:hashes.filter(p->p.getFileName().toString().matches("[a-f0-9]{64}")).toList()) {
            var lease=lease(Long.valueOf(product.getFileName().toString()),hash.getFileName().toString());
            if(expired(lease)) found.add(lease);
            if(found.size()>=1000) return java.util.List.copyOf(found);
          }
        }
      }
    } catch(IOException error) {throw new IllegalStateException("临时附件目录读取失败",error);}
    return java.util.List.copyOf(found);
  }

  /** 原件按产品和内容共用。保存成功后只撤掉临时标记，重复上传同一文件也不会重新计时。 */
  synchronized void retain(Long productId, String hash) {
    withUploadLock(productId, () -> {
      try { return Files.deleteIfExists(directory(productId, hash).resolve("temporary.json")); }
      catch (IOException error) { throw new IllegalStateException("无法移除原表的临时标记", error); }
    });
  }

  /** Caller holds the product transaction lock before entering this file critical section. */
  synchronized boolean discard(Long productId,String hash,Long actorId,java.util.function.BooleanSupplier referenced) {
    return withUploadLock(productId,()->discardFile(productId,hash,actorId,referenced));
  }
  private boolean discardFile(Long productId,String hash,Long actorId,java.util.function.BooleanSupplier referenced) {
    var lease=lease(productId,hash);
    if(lease==null || actorId==null && !expired(lease)) return false;
    if(actorId!=null && !lease.owners().contains(actorId))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN,"不能清理其他人的临时附件");
    if(referenced.getAsBoolean()) return false;
    if(actorId!=null && lease.owners().size()>1) {
      var remaining=new java.util.HashSet<>(lease.owners());remaining.remove(actorId);
      writeLease(productId,hash,new Lease(productId,hash,java.util.Set.copyOf(remaining),lease.expiresAt()));return false;
    }
    Path dir=directory(productId,hash);
    try {
      Files.deleteIfExists(dir.resolve("metadata.json"));Files.deleteIfExists(dir.resolve("content.xlsx"));Files.deleteIfExists(dir.resolve("temporary.json"));
      try(var remaining=Files.list(dir)) {if(remaining.findAny().isPresent()) return true;}
      Files.deleteIfExists(dir);return true;
    } catch(IOException error) {throw new IllegalStateException("临时附件清理失败",error);}
  }
  /** API and worker may share the directory; a renewal and cleanup must use the same file lock. */
  private <T> T withUploadLock(Long productId,java.util.function.Supplier<T> operation) {
    if(productId==null || productId<=0) throw new IllegalArgumentException("补录产品标识无效");
    Path directory=root.resolve(productId.toString());
    try {
      Files.createDirectories(directory);
      try(var channel=java.nio.channels.FileChannel.open(directory.resolve(".uploads.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
          var lock=channel.lock()) {return operation.get();}
    } catch(IOException error) {throw new IllegalStateException("临时附件目录无法锁定",error);}
  }
  private void writeLease(Long productId,String hash,Lease lease) {
    Path dir=directory(productId,hash),temporary=null;
    try {
      Files.createDirectories(dir);temporary=Files.createTempFile(dir,".lease-",".tmp");
      Files.write(temporary,json.writeValueAsBytes(lease));
      Files.move(temporary,dir.resolve("temporary.json"),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    } catch(IOException error) {throw new IllegalStateException("临时附件信息保存失败",error);}
    finally {if(temporary!=null) try {Files.deleteIfExists(temporary);} catch(IOException ignored) {}}
  }

  public static String sha256(byte[] bytes) {
    try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
    catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
  }

  private Path directory(Long productId, String hash) {
    if (productId == null || productId <= 0 || hash == null || !hash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("补录文件标识无效");
    return root.resolve(productId.toString()).resolve(hash);
  }
  private record Metadata(String fileName, String sha256, long size) {}
  public record StoredFile(String fileName, String sha256, byte[] bytes) {}
}
