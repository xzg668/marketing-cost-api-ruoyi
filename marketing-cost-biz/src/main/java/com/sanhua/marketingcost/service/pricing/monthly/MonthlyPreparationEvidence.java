package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.entity.PricePrepareItem;
import com.sanhua.marketingcost.service.MakePartProcessTypePolicy;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapInputs;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Preserves existing calculator evidence while carrying its exact monthly price inputs. */
public final class MonthlyPreparationEvidence {
  private final MonthlyPriceDocumentCodec codec;
  private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
      .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

  public MonthlyPreparationEvidence(MonthlyPriceDocumentCodec codec) { this.codec = codec; }

  /** New repricing writes only. Keep aggregate layout and every value; compact known envelopes. */
  public String compact(PricePrepareItem row) {
    String original = row.getInputSnapshotJson();
    if (original == null || original.isBlank()) return original;
    if (MonthlyPreparationPrice.KIND.equals(row.getResultRefType())) return codec.compactPreparation(original);
    try {
      var root = json.readTree(original);
      if (!(root instanceof ObjectNode object)
          || !java.util.Set.of("MAKE_PART_V1", "PACKAGE_PRICE_V1").contains(root.path("calculatorVersion").asText()))
        return original;
      compactText(object, "monthlyInputs");
      for (var value : object.path("rows")) {
        compactText((ObjectNode) value, "rawInputSnapshotJson");
        compactText((ObjectNode) value, "scrapInputSnapshotJson");
      }
      for (var value : object.path("components")) {
        var input = value.path("inputs");
        if (input.isObject() && input.has("schemaVersion") && input.has("document"))
          ((ObjectNode) value).set("inputs", json.readTree(codec.compact(input.toString())));
      }
      return json.writeValueAsString(object);
    } catch (java.io.IOException failure) { throw new IllegalArgumentException("准备计算底稿损坏", failure); }
  }

  private void compactText(ObjectNode row, String field) throws java.io.IOException {
    var value = row.get(field);
    if (value == null || value.isNull()) return;
    if (!value.isTextual()) throw new IllegalArgumentException("准备计算底稿信封必须保存为文本：" + field);
    var input = json.readTree(value.textValue());
    if (input.isObject() && input.has("schemaVersion") && input.has("document"))
      row.put(field, codec.compact(value.textValue()));
  }

  public MonthlyPreparationInputs capture(PricePrepareItem row, MonthlyAdoptionPlan plan, String path) {
    if (MonthlyPreparationPrice.KIND.equals(row.getResultRefType()))
      return MonthlyPreparationInputs.captureDirect(plan, path);
    String root = MonthlyBomPricingScope.pathKey(path);
    String ownedPrefix = "MAKE_PART_PRICE".equals(row.getResultRefType()) ? root + "/make-"
        : row.getResultRefType() != null && row.getResultRefType().startsWith("PACKAGE") ? root + "/pack-" : null;
    if (ownedPrefix == null) return MonthlyPreparationInputs.capture(plan, path);
    // Manufacturing and packaging record their own consumption under synthetic paths.
    // Other priced BOM descendants belong to separate preparation rows, even when
    // they consume the same material. Formula dependencies are retained by capture.
    var uses = plan.uses().stream().filter(use -> MonthlyBomPricingScope.pathKey(use.path()).startsWith(ownedPrefix)).toList();
    return MonthlyPreparationInputs.capture(new MonthlyAdoptionPlan(plan.selections(), uses, java.util.Set.of()), root);
  }

  public String attach(PricePrepareItem row, MonthlyPreparationInputs inputs) {
    if (MonthlyPreparationPrice.KIND.equals(row.getResultRefType())) {
      return codec.encode(codec.decode(row.getInputSnapshotJson(), MonthlyPreparationPrice.class).withInputs(inputs));
    }
    try {
      var original = json.readTree(row.getInputSnapshotJson());
      if (!(original instanceof ObjectNode object)
          || !java.util.Set.of("MAKE_PART_V1", "PACKAGE_PRICE_V1").contains(object.path("calculatorVersion").asText()))
        throw new IllegalArgumentException("当前聚合准备缺少制造或包装计算底稿");
      object.put("monthlyInputs", codec.encode(inputs));
      return json.writeValueAsString(object);
    } catch (java.io.IOException failure) { throw new IllegalArgumentException("准备计算底稿损坏", failure); }
  }

  /** Null is reserved for explicit old-history evidence, never invented from current sources. */
  public MonthlyPreparationInputs read(PricePrepareItem row) {
    return read(row, null);
  }

  /** 只收集实际参与毛坯或委外投料重量计算的联动原稿行，普通采购不依赖当前净重。 */
  MonthlyPreparationInputs read(PricePrepareItem row, Set<Long> weightRules) {
    return read(row, weightRules, null);
  }

  MonthlyPreparationInputs read(PricePrepareItem row, Set<Long> weightRules,
      List<Map<String, Object>> recoveries) {
    if (row.getInputSnapshotJson() == null || row.getInputSnapshotJson().isBlank()) return null;
    if (MonthlyPreparationPrice.KIND.equals(row.getResultRefType())) {
      var price = codec.decode(row.getInputSnapshotJson(), MonthlyPreparationPrice.class);
      var shape = price.materialShapeEvidence();
      if (recoveries != null && shape != null && OutsourceScrapInputs.ZERO_RECOVERY.equals(shape.get("kind"))) {
        recoveries.add(shape);
      }
      if (weightRules != null && shape != null && "OUTSOURCE_SCRAP_V1".equals(shape.get("kind"))) {
        if (recoveries != null) recoveries.add(shape);
        var quote = json.valueToTree(shape.get("weightQuote"));
        collectRule(quote.at("/selection/fact/evidence/json").asText(""), weightRules);
      }
      return price.monthlyInputs();
    }
    try {
      var snapshot = json.readTree(row.getInputSnapshotJson());
      var inputs = snapshot.get("monthlyInputs");
      if (inputs == null) return null;
      if (!inputs.isTextual()) throw new IllegalArgumentException("聚合准备月价依据必须完整保存为文本信封");
      var captured = codec.decode(inputs.textValue(), MonthlyPreparationInputs.class);
      if (weightRules != null && "MAKE_PART_V1".equals(snapshot.path("calculatorVersion").asText())) {
        var rows = snapshot.path("rows");
        var selections = captured.plan().selections();
        for (int i = 0; i < rows.size(); i++) {
          if (!MakePartProcessTypePolicy.PROCESS_TYPE_BLANK.equals(rows.path(i).path("itemProcessType").asText())) continue;
          String path = captured.rootPath() + "/make-" + i + "/raw";
          for (var use : captured.uses()) {
            if (path.equals(MonthlyBomPricingScope.pathKey(use.path()))) {
              var selection = selections.get(use.request());
              collectRule(selection.fact().evidence().json(), weightRules);
            }
          }
        }
      }
      return captured;
    } catch (java.io.IOException failure) { throw new IllegalArgumentException("准备计算底稿损坏", failure); }
  }

  private void collectRule(String evidence, Set<Long> ids) {
    if (evidence.isBlank()) return;
    var fact = codec.decode(codec.wrap(evidence), com.fasterxml.jackson.databind.JsonNode.class);
    if (!"LINKED".equals(fact.path("sourceKind").asText())) return;
    long id = fact.at("/source/selected/id").asLong(fact.at("/source/selectedRule/id").asLong());
    if (id > 0) ids.add(id);
  }
}
