package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

/** Shared lossless JSON text envelope, separate from database JSON numeric interpretation. */
@Component
public final class MonthlyPriceDocumentCodec {
  // V1 原文，V2 整篇压缩，V3 仅用于需由数据库核对月价关联的直采备价。
  private record Document(int schemaVersion, String document, @JsonInclude(JsonInclude.Include.NON_NULL) String packed) {
    Document(int version, String document) { this(version, document, null); }
    Document {
      if (document == null || schemaVersion < 1 || schemaVersion > 3 || (schemaVersion == 3) != (packed != null))
        throw new IllegalArgumentException("Unsupported monthly price document envelope");
    }
  }
  private record DecodedKey(String encoded, Class<?> type) {}
  private record DecodedValue(Object value, int weight) {}
  private static final int MAX_EXPANDED_BYTES = 64 * 1024 * 1024;
  private static final int CACHED_TEXT_LIMIT = 64 * 1024;
  // Only exact immutable text is reused. Database facts/decisions and mutable JSON objects are not cached here.
  private final Cache<String,String> envelopes = textCache();
  private final Cache<String,String> documents = textCache();
  // These records defensively copy every collection. Mutable JSON trees/DTOs are never shared.
  // The exact document is the key: a changed snapshot must be parsed and validated again.
  private final Cache<DecodedKey, DecodedValue> decoded = Caffeine.newBuilder()
          .maximumWeight(64L * 1024 * 1024)
          .weigher((DecodedKey key, DecodedValue value) -> value.weight())
          .expireAfterAccess(Duration.ofMinutes(5)).build();
  private final ObjectMapper json;

  public MonthlyPriceDocumentCodec(ObjectMapper mapper) {
    json = mapper.copy().registerModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    // An envelope holds a whole bounded document as one string, including base64 expansion.
    json.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
        .maxNumberLength(1024*1024).maxStringLength(2 * MAX_EXPANDED_BYTES).build());
    json.getFactory().enable(StreamReadFeature.USE_FAST_BIG_NUMBER_PARSER.mappedFeature());
  }

  public String encode(Object value) {
    try { return wrap(json.writeValueAsString(value)); }
    catch (java.io.IOException failure) { throw new IllegalArgumentException("Cannot encode monthly price document", failure); }
  }

  public <T> T decode(String encoded, Class<T> type) {
    if (type == MonthlyPreparationPrice.class || type == MonthlyPreparationInputs.class
        || type == MonthlyPriceApplicability.class) {
      return type.cast(decoded.get(new DecodedKey(encoded, type), key -> {
        String document = unwrap(key.encoded());
        return new DecodedValue(read(document,type), (int)Math.min(Integer.MAX_VALUE,
            128L + 2L * key.encoded().length() + 6L * document.length()));
      }).value());
    }
    return decodeUncached(encoded, type);
  }

  private <T> T decodeUncached(String encoded, Class<T> type) {
    return read(unwrap(encoded),type);
  }

  /** Bind an already parsed document with the same numeric, property and date rules as decode. */
  public <T> T readTree(com.fasterxml.jackson.databind.JsonNode document, Class<T> type) {
    try { return json.treeToValue(document, type); }
    catch (com.fasterxml.jackson.core.JsonProcessingException treeFailure) {
      // A DecimalNode such as 1.00 can render as the integer literal 1 on the historical text path.
      // The codec's writer also knows how to emit the Java time fields of embedded adopted facts.
      try {
        byte[] text=json.writer().without(com.fasterxml.jackson.core.JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN)
            .writeValueAsBytes(document);
        return json.readValue(text,type);
      } catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid monthly price document", failure); }
    }
  }

  private <T> T read(String document, Class<T> type) {
    try { return json.readValue(document, type); }
    catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid monthly price document", failure); }
  }

  public String wrap(String document) {
    boolean reusable=document!=null && document.length()<=CACHED_TEXT_LIMIT;
    String cached=reusable?envelopes.getIfPresent(document):null;
    if(cached!=null)return cached;
    try {
      String encoded=json.writeValueAsString(new Document(1, document));
      if(reusable && encoded.length()<=CACHED_TEXT_LIMIT)envelopes.put(document,encoded);
      return encoded;
    }
    catch (java.io.IOException failure) { throw new IllegalArgumentException("Cannot encode document envelope", failure); }
  }

  public String unwrap(String encoded) {
    boolean reusable=encoded!=null && encoded.length()<=CACHED_TEXT_LIMIT;
    String cached=reusable?documents.getIfPresent(encoded):null;
    if(cached!=null)return cached;
    var value = envelope(encoded);
    String document = switch (value.schemaVersion()) {
      case 1 -> value.document();
      case 2 -> expand(value.document());
      case 3 -> {
        String original = expand(value.packed());
        MonthlyPreparationLink.verify(json, original, value.document());
        yield original;
      }
      default -> throw new IllegalArgumentException("Unsupported monthly price document envelope");
    };
    if (reusable && document.length() <= CACHED_TEXT_LIMIT) documents.put(encoded, document);
    return document;
  }

  private Document envelope(String encoded) {
    try {
      var value = json.readValue(encoded, Document.class);
      if (value == null) throw new IllegalArgumentException("Missing monthly price document envelope");
      return value;
    } catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid document envelope", failure); }
  }

  /** 新财务行复用原 OA 依据。仅旧 V2 需补出数据库可读的关联字段。 */
  public String forPreparationCopy(String encoded) {
    return envelope(encoded).schemaVersion() == 2 ? compactPreparation(encoded) : encoded;
  }

  private static Cache<String,String> textCache() {
    return Caffeine.newBuilder().maximumWeight(8L*1024*1024)
        .weigher((String key,String value)->128+2*key.length()+2*value.length())
        .expireAfterAccess(Duration.ofMinutes(5)).build();
  }

  /** Explicit opt-in for lossless storage; callers retain outer metadata needed by SQL readers. */
  public String compact(String encoded) {
    return compact(encoded, false);
  }

  public String compactPreparation(String encoded) {
    return compact(encoded, true);
  }

  private String compact(String encoded, boolean exposeLink) {
    String document = unwrap(encoded);
    String original = exposeLink ? wrap(document) : encoded;
    byte[] bytes = document.getBytes(StandardCharsets.UTF_8);
    if (bytes.length < 1024) return original;
    if (bytes.length > MAX_EXPANDED_BYTES) throw new IllegalArgumentException("Monthly document exceeds storage limit");
    try {
      var output = new java.io.ByteArrayOutputStream();
      try (var gzip = new java.util.zip.GZIPOutputStream(output)) { gzip.write(bytes); }
      String payload = java.util.Base64.getEncoder().encodeToString(output.toByteArray());
      var envelope = exposeLink
          ? new Document(3, MonthlyPreparationLink.project(json, document), payload)
          : new Document(2, payload);
      String packed = json.writeValueAsString(envelope);
      return packed.length() < original.length() ? packed : original;
    } catch (java.io.IOException failure) { throw new IllegalArgumentException("Cannot compact monthly document",failure); }
  }

  private String expand(String encoded) {
    try (var gzip = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(encoded)))) {
      var output = new java.io.ByteArrayOutputStream();
      byte[] buffer = new byte[8192]; int total=0, count;
      while ((count=gzip.read(buffer))!=-1) {
        total+=count;
        if (total>MAX_EXPANDED_BYTES) throw new IllegalArgumentException("Expanded monthly document exceeds storage limit");
        output.write(buffer,0,count);
      }
      return StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
          .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(output.toByteArray())).toString();
    } catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid compact monthly document",failure); }
  }

  public void validateObject(String document) {
    try {
      var value=json.readTree(document);
      if (value==null || !value.isObject() || value.isEmpty()) throw new IllegalArgumentException("Nonempty snapshot object required");
    } catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid snapshot JSON",failure); }
  }

  public void validateSourceRows(String document) {
    try {
      var rows=json.readTree(document);
      if (rows==null || !rows.isArray() || rows.isEmpty()) throw new IllegalArgumentException("Source row coordinates required");
      var seen=new java.util.HashSet<Integer>();
      for (var row : rows) {
        if (!row.isIntegralNumber() || !row.canConvertToInt() || row.intValue()<2 || !seen.add(row.intValue())) {
          throw new IllegalArgumentException("Invalid source worksheet row coordinate");
        }
      }
    } catch (java.io.IOException failure) { throw new IllegalArgumentException("Invalid source row coordinates",failure); }
  }

  public static String sha256(String value) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("JVM must provide SHA-256", impossible); }
  }
}
