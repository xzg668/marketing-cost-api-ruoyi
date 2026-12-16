package com.sanhua.marketingcost.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.FinanceFactorImportContext;
import com.sanhua.marketingcost.dto.PriceItemImportResponse;
import com.sanhua.marketingcost.dto.PriceLinkedImportCommand;
import com.sanhua.marketingcost.dto.PriceLinkedType2ImportPreviewResponse;
import com.sanhua.marketingcost.dto.PriceLinkedType2ImportPreviewResponse.RowPreview;
import com.sanhua.marketingcost.entity.FactorUploadBatch;
import com.sanhua.marketingcost.entity.PriceLinkedItem;
import com.sanhua.marketingcost.mapper.FactorIdentityMapper;
import com.sanhua.marketingcost.mapper.FactorUploadBatchMapper;
import com.sanhua.marketingcost.mapper.PriceLinkedItemMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.security.PermissionService;
import com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader;
import com.sanhua.marketingcost.service.impl.OriginalLinkedWorkbookParser.Rule;
import com.sanhua.marketingcost.service.pricing.FactorPriceScope;
import com.sanhua.marketingcost.service.pricing.PriceFactorContext;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 公共联动原稿：完整只读预检、确认时版本复核、整批追加规则；不写公共因素价格。 */
@Service
public class OriginalLinkedImportService {
  public static final String VOIDED = "VOIDED";

  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingState pendingState;

  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.pricing.monthly.VoidedSourceMonthlyPrices withdrawnMonthly;

  private static final BigDecimal VAT = new BigDecimal("1.13");
  private final LinkedApprovalImportContext approvalContext;
  private final OriginalLinkedWorkbookParser parser;
  private final OriginalLinkedRuleCalculator calculator;
  private final OriginalLinkedRuleSnapshot snapshots;
  private final FinanceFactorPriceReader finance;
  private final FactorIdentityMapper identities;
  private final FactorUploadBatchMapper batches;
  private final PriceLinkedItemMapper items;
  private final ObjectMapper json;
  private final TransactionTemplate transaction;
  private final com.sanhua.marketingcost.service.pricing.FinanceEffectivePriceService
      effectivePrices;

  public OriginalLinkedImportService(
      OriginalLinkedWorkbookParser parser,
      OriginalLinkedRuleCalculator calculator,
      OriginalLinkedRuleSnapshot snapshots,
      FinanceFactorPriceReader finance,
      FactorIdentityMapper identities,
      FactorUploadBatchMapper batches,
      PriceLinkedItemMapper items,
      ObjectMapper json,
      PlatformTransactionManager transactions,
      com.sanhua.marketingcost.service.pricing.FinanceEffectivePriceService effectivePrices) {
    this(parser, calculator, snapshots, finance, identities, batches, items, json, transactions,
        effectivePrices, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public OriginalLinkedImportService(
      OriginalLinkedWorkbookParser parser,
      OriginalLinkedRuleCalculator calculator,
      OriginalLinkedRuleSnapshot snapshots,
      FinanceFactorPriceReader finance,
      FactorIdentityMapper identities,
      FactorUploadBatchMapper batches,
      PriceLinkedItemMapper items,
      ObjectMapper json,
      PlatformTransactionManager transactions,
      com.sanhua.marketingcost.service.pricing.FinanceEffectivePriceService effectivePrices,
      LinkedApprovalImportContext approvalContext) {
    this.approvalContext = approvalContext;
    this.parser = parser;
    this.calculator = calculator;
    this.snapshots = snapshots;
    this.finance = finance;
    this.identities = identities;
    this.batches = batches;
    this.items = items;
    this.json = json;
    this.transaction = new TransactionTemplate(transactions);
    this.effectivePrices = effectivePrices;
    // 分流器的技术补录事务不承载公共发布；每次冲突重试必须开启独立事务。
    this.transaction.setPropagationBehavior(
        org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public PriceLinkedType2ImportPreviewResponse preview(PriceLinkedImportCommand command) {
    return prepare(command, scope(command)).preview();
  }

  public static boolean canVoid(FactorUploadBatch batch) {
    return "PUBLISHED".equals(batch.getStatus()) && canManageUpload(batch);
  }

  private static boolean canManageUpload(FactorUploadBatch batch) {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !auth.isAuthenticated()) return false;
    var authorities = auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).toList();
    if (!authorities.contains(PermissionService.ALL_PERMISSION)
        && !authorities.contains("price:linked-item:import")) return false;
    if (isAdministrator()) return true;
    return Objects.equals(batch.getBusinessUnitType(), BusinessUnitContext.getCurrentBusinessUnitType())
        && (auth.getName().equals(batch.getUploadedBy()) || authorities.contains("price:linked-item:admin")
            || authorities.contains("price:finance-base:admin"));
  }

  private static boolean isAdministrator() {
    var auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getAuthorities().stream()
        .anyMatch(authority -> "ROLE_ADMIN".equalsIgnoreCase(authority.getAuthority()));
  }

  @Transactional(readOnly = true)
  public long previewVoid(long id, String pricingMonth, String businessUnitType) {
    String unit = voidBusinessUnit(businessUnitType);
    var batch = uploadForVoid(id, FactorPriceScope.month(pricingMonth), unit, false);
    if (!canVoid(batch)) throw new IllegalArgumentException("这次导入已作废，请刷新文件清单");
    return items.selectCount(rulesForVoid(batch));
  }

  public void voidUpload(long id, String pricingMonth, String businessUnitType, long expectedRuleCount) {
    String unit = voidBusinessUnit(businessUnitType);
    String month = FactorPriceScope.month(pricingMonth);
    transaction.executeWithoutResult(status -> {
      identities.lockForFinancePublication(unit);
      var batch = uploadForVoid(id, month, unit, true);
      if (VOIDED.equals(batch.getStatus())) return;
      // Current selection excludes these rules. Historical price and workbook references remain readable.
      var now = LocalDateTime.now();
      var withdrawn = new PriceLinkedItem();
      withdrawn.setRuleStatus(PriceLinkedItem.VOIDED);
      withdrawn.setUpdatedAt(now);
      if (items.update(withdrawn, rulesForVoid(batch)) != expectedRuleCount)
        throw new IllegalArgumentException("受影响的条数已变化，请重新预览后再确认");
      int affected = batches.update(null, Wrappers.lambdaUpdate(FactorUploadBatch.class)
          .eq(FactorUploadBatch::getId, batch.getId())
          .eq(FactorUploadBatch::getStatus, "PUBLISHED")
          .set(FactorUploadBatch::getStatus, VOIDED)
          .set(FactorUploadBatch::getUpdatedAt, now));
      if (affected != 1) throw new IllegalArgumentException("导入状态已变化，请刷新后再试");
      refreshEffectivePrices(new Scope(unit, List.of(batch.getPriceOrgCode()), month));
    });
  }

  public void voidRow(long id,String businessUnitType) {
    String unit=voidBusinessUnit(businessUnitType);
    transaction.executeWithoutResult(status->{
      identities.lockForFinancePublication(unit);
      var row=items.selectOne(Wrappers.lambdaQuery(PriceLinkedItem.class)
          .eq(PriceLinkedItem::getId,id).eq(PriceLinkedItem::getBusinessUnitType,unit)
          .eq(PriceLinkedItem::getSourceKind,"PUBLIC").eq(PriceLinkedItem::getDeleted,0)
          .last("FOR UPDATE"));
      if(row==null)throw new org.springframework.web.server.ResponseStatusException(
          org.springframework.http.HttpStatus.NOT_FOUND,"联动价格不存在");
      if(VOIDED.equals(row.getRuleStatus()))return;
      if(!Set.of("PUBLISHED","LEGACY").contains(row.getRuleStatus()))
        throw new IllegalArgumentException("这条联动价格当前不参与取价");
      items.update(null,Wrappers.lambdaUpdate(PriceLinkedItem.class).eq(PriceLinkedItem::getId,id)
          .set(PriceLinkedItem::getRuleStatus,VOIDED).set(PriceLinkedItem::getUpdatedAt,LocalDateTime.now()));
      withdrawnMonthly.linkedRow(unit,id);
      if(pendingState!=null)pendingState.changed(new com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingState.Change(
          Set.of("PRICE"),unit,Set.of(row.getMaterialCode()),Set.of()));
    });
  }

  private String voidBusinessUnit(String requested) {
    String unit = Objects.toString(requested, "").trim().toUpperCase(Locale.ROOT);
    if (!List.of("COMMERCIAL", "HOUSEHOLD").contains(unit)) throw new IllegalArgumentException("请选择业务单元");
    if (!isAdministrator() && !unit.equals(BusinessUnitContext.getCurrentBusinessUnitType()))
      throw new AccessDeniedException("无权作废其他业务单元的原稿");
    return unit;
  }

  private FactorUploadBatch uploadForVoid(long id, String month, String unit, boolean lock) {
    var batch = batches.selectOne(Wrappers.lambdaQuery(FactorUploadBatch.class)
        .eq(FactorUploadBatch::getId, id)
        .eq(FactorUploadBatch::getBusinessUnitType, unit)
        .eq(FactorUploadBatch::getPriceMonth, month)
        .eq(FactorUploadBatch::getImportType, "LINKED_ORIGINAL")
        .in(FactorUploadBatch::getStatus, "PUBLISHED", VOIDED)
        .isNull(FactorUploadBatch::getTechnicalVersionId)
        .last(lock, "FOR UPDATE"));
    if (batch == null || !canManageUpload(batch)) throw new AccessDeniedException("无权作废该导入记录");
    return batch;
  }

  private LambdaQueryWrapper<PriceLinkedItem> rulesForVoid(FactorUploadBatch batch) {
    // Month carry-forward keeps this source ID. Those copies retire with the original workbook.
    return Wrappers.lambdaQuery(PriceLinkedItem.class)
        .eq(PriceLinkedItem::getSourceUploadBatchId, batch.getId())
        .eq(PriceLinkedItem::getRuleStatus, "PUBLISHED")
        .eq(PriceLinkedItem::getSourceKind, "PUBLIC")
        .eq(PriceLinkedItem::getExpressionVersion, OriginalLinkedRuleSnapshot.VERSION)
        .eq(PriceLinkedItem::getBusinessUnitType, batch.getBusinessUnitType())
        .eq(PriceLinkedItem::getOrgCode, batch.getPriceOrgCode())
        .eq(PriceLinkedItem::getDeleted, 0);
  }

  public PriceItemImportResponse confirm(PriceLinkedImportCommand command) {
    Scope scope = scope(command);
    String fileHash = PriceLinkedImportFileDigest.sha256(command.getFileBytes());
    if (!fileHash.equalsIgnoreCase(Objects.toString(command.getExpectedPreviewSha256(), "")))
      throw new IllegalArgumentException("文件SHA-256与预检不一致，请重新预检");
    if (command.getPreviewFingerprint() == null || command.getPreviewFingerprint().isBlank())
      throw new IllegalArgumentException("确认原稿导入必须携带完整预检版本，请先预检");
    for (int attempt = 0; attempt < 3; attempt++) {
      try {
        return transaction.execute(
            status -> {
              // 与财务发布共用目录锁，保证复核至保存期间财务版本不被另一个发布改变。
              identities.lockForFinancePublication(scope.businessUnit());
              Prepared checked = prepare(command, scope);
              if (!checked.preview().isCanConfirm())
                throw new IllegalArgumentException(
                    "原稿预检存在错误，整批未发布：" + checked.preview().getErrors().getFirst().getMessage());
              var currentBatchIds =
                  checked.previous().values().stream()
                      .map(PriceLinkedItem::getSourceUploadBatchId)
                      .filter(Objects::nonNull)
                      .distinct()
                      .toList();
              List<FactorUploadBatch> replay =
                  currentBatchIds.isEmpty()
                      ? List.of()
                      : batches.selectList(
                          Wrappers.lambdaQuery(FactorUploadBatch.class)
                              .eq(FactorUploadBatch::getBusinessUnitType, scope.businessUnit())
                              .in(FactorUploadBatch::getPriceOrgCode, scope.orgs())
                              .eq(FactorUploadBatch::getPriceMonth, scope.month())
                              .eq(FactorUploadBatch::getImportType, "LINKED_ORIGINAL")
                              .eq(FactorUploadBatch::getStatus, "PUBLISHED")
                              .eq(FactorUploadBatch::getFileSha256, fileHash)
                              .in(FactorUploadBatch::getId, currentBatchIds)
                              .orderByDesc(FactorUploadBatch::getId));
              var replayIds =
                  replay.stream()
                      .map(FactorUploadBatch::getId)
                      .collect(java.util.stream.Collectors.toSet());
              if (checked.replay() && replay.size() == scope.orgs().size()
                  && checked.rules().stream()
                      .allMatch(
                          rule -> {
                            var prior = checked.previous().get(rule.identity().identityKey());
                            return prior != null && !VOIDED.equals(prior.getRuleStatus())
                                && replayIds.contains(prior.getSourceUploadBatchId());
                          }))
                return complete(response(replay, true, checked.groups().size()), scope);
              if (!checked
                  .preview()
                  .getPreviewFingerprint()
                  .equals(command.getPreviewFingerprint()))
                throw new IllegalArgumentException("原稿、导入月份、财务基价或物料规则版本已变化，请重新预检后发布");
              return complete(save(command, scope, checked), scope);
            });
      } catch (PessimisticLockingFailureException error) {
        if (attempt == 2) throw error;
      }
    }
    throw new IllegalStateException("原稿发布事务未完成");
  }

  private Prepared prepare(PriceLinkedImportCommand command, Scope scope) {
    return prepare(command, scope, null);
  }

  /** 文件夹服务已持有事务及业务目录锁；原件保留，只有确定采用的来源行进入规则表。 */
  public PriceItemImportResponse stageSelectedInTransaction(
      PriceLinkedImportCommand command, java.util.Set<String> selectedRows) {
    if (!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("选择发布必须与文件夹处理结果在同一事务内保存");
    if (selectedRows == null || selectedRows.isEmpty()) throw new IllegalArgumentException("未选择原稿来源行");
    Scope scope = scope(command, selectedRows);
    identities.lockForFinancePublication(scope.businessUnit());
    Prepared checked = prepare(command, scope, selectedRows);
    if (!checked.preview().isCanConfirm())
      throw new IllegalArgumentException("所选原稿行无法发布：" + checked.preview().getErrors());
    if (checked.rules().size() != selectedRows.size())
      throw new IllegalArgumentException("所选来源行包含无价、缺失或重复定位，未发布");
    boolean replay = checked.rules().stream().allMatch(rule -> {
      var prior = checked.previous().get(rule.identity().identityKey());
      return prior != null && checked.inputVersionFingerprint().equals(snapshots.inputVersionFingerprint(prior));
    });
    if (replay) {
      var ids = checked.rules().stream().map(rule -> checked.previous().get(rule.identity().identityKey())
          .getSourceUploadBatchId()).distinct().toList();
      return response(batches.selectBatchIds(ids), true, checked.rules().size());
    }
    return save(command, scope, checked, "STAGED");
  }

  private Prepared prepare(PriceLinkedImportCommand command, Scope scope, java.util.Set<String> selectedRows) {
    var preview = new PriceLinkedType2ImportPreviewResponse();
    preview.setTemplateType("ORIGINAL");
    preview.setExpressionVersion(OriginalLinkedRuleSnapshot.VERSION);
    preview.setFileSha256(PriceLinkedImportFileDigest.sha256(command.getFileBytes()));
    Map<String, java.util.Set<String>> keysByOrg = new LinkedHashMap<>();
    Map<String, PriceFactorContext> financialByOrg = new LinkedHashMap<>();
    for (String org : scope.orgs()) {
      keysByOrg.put(
          org, new LinkedHashSet<>(identities.findFinanceManagedKeys(scope.businessUnit(), org)));
      try {
        financialByOrg.put(
            org,
            finance.readDefault(
                new FinanceFactorImportContext(
                    scope.businessUnit(), org, scope.month(), null, null),
                "IMPORT_PREVIEW"));
      } catch (FinanceFactorPriceReader.MissingPublicationException waiting) {
        // 文件结构与原输入仍可验证；原始工作簿保留至财务发布时绑定因素。
      } catch (IllegalArgumentException issue) {
        error(preview, command, null, null, null, issue.getMessage());
      }
    }
    var parsed =
        parser.parseWithCatalog(
            command.getFileBytes(),
            command.getSourceFileName(),
            scope.businessUnit(),
            keysByOrg::get,
            approvalContext == null
                ? new OriginalLinkedWorkbookParser.ImportContext(command.getPriceOrgCode(), Map.of())
                : approvalContext.read(command.getFileBytes(), command.getPriceOrgCode()),
            scope.month(), selectedRows == null);
    if (selectedRows != null) parsed = new OriginalLinkedWorkbookParser.ParsedWorkbook(
        parsed.rules().stream().filter(r -> selectedRows.contains(r.sheet() + "!" + r.row())).toList(),
        parsed.errors().stream().filter(e -> e.row() == null || selectedRows.contains(e.sheet() + "!" + e.row())).toList());
    preview.setNotices(parsed.notices());
    var weights = com.sanhua.marketingcost.formula.workbook.OriginalQuoteWeightColumns.index(command.getFileBytes());
    for (var issue : parsed.errors())
      error(preview, command, issue.sheet(), issue.row(), issue.materialCode(), issue.message());
    var versions = versions(scope, selectedRows != null);
    Map<String, PriceLinkedItem> previous = new LinkedHashMap<>();
    versions.forEach(item -> previous.putIfAbsent(item.getRuleIdentityKey(), item));
    Map<String, Long> previousIds = new LinkedHashMap<>();
    Map<String, Rule> seen = new LinkedHashMap<>();
    var factorCells = new LinkedHashSet<String>();
    for (Rule rule : parsed.rules()) {
      var key = rule.identity();
      var row = new RowPreview();
      row.setRuleIdentity(key.identityKey());
      row.setOrgCode(key.orgCode());
      row.setUnit(key.unit());
      row.setSourceCell(rule.cell());
      row.setSourceSheetName(rule.sheet());
      row.setSourceRowNumber(rule.row());
      row.setMaterialCode(key.materialCode());
      row.setSupplierCode(key.supplierCode());
      row.setSupplierName(key.supplierName());
      row.setSourceFormula(rule.sourceFormula());
      row.setQuoteWeightBasis(weights.get(rule.sheet(), rule.row(), rule.identity().materialCode(),
          rule.identity().supplierCode()).basis());
      row.setSystemFormula(rule.compiled().expression());
      row.setTaxIncluded(rule.taxIncluded() ? 1 : 0);
      row.setExcelTaxIncludedPrice(
          rule.taxIncluded() ? rule.originalPrice() : rule.originalPrice().multiply(VAT));
      row.setExcelTaxExcludedPrice(
          rule.taxIncluded()
              ? rule.originalPrice().divide(VAT, MathContext.DECIMAL128)
              : rule.originalPrice());
      row.setMatchStatus("MATCHED");
      preview.getRows().add(row);
      // 月度调价按文件夹选择行，沿用供管部原稿。只有联动价格表单独上传要逐行填写用途。
      String source = selectedRows == null ? parsed.sourceName(rule) : "供管部原稿";
      row.setSourceName(source);
      String sourceError = sourceError(source);
      if (sourceError != null) {
        error(preview, command, rule.sheet(), rule.row(), key.materialCode(), sourceError);
        row.setMatchStatus("INVALID");
        row.setMessage(sourceError);
        continue;
      }
      rule.factors().values().forEach(factor -> factorCells.add(factor.address().toString()));
      var prior = previous.get(key.identityKey());
      previousIds.put(key.identityKey(), prior == null ? 0L : prior.getId());
      Rule repeated = seen.putIfAbsent(key.identityKey(), rule);
      if (repeated != null) {
        preview.setDuplicateRowCount(preview.getDuplicateRowCount() + 1);
        if (!sameCalculation(repeated, rule)) {
          row.setMatchStatus("ALTERNATIVE_SOURCE");
          row.setMessage("同一供应商的不同规则全部保留，按适用基价分别计算后取最高有效价");
        } else row.setMatchStatus("DUPLICATE_SOURCE");
      }
      PriceFactorContext financial = financialByOrg.get(key.orgCode());
      if (financial == null) {
        row.setImportable(true);
        row.setMatchStatus("WAIT_FINANCE_BASE");
        row.setMessage("原稿可保存，待该组织财务基价发布后生成有效价");
        continue;
      }
      try {
        var context =
            new PriceFactorContext(
                key.materialCode(), financial.months(), financial.financial(), null);
        var result = calculator.calculate(rule, context);
        row.setCalculatedInputs(result.inputs());
        row.setOriginalFactors(
            rule.factors().entrySet().stream()
                .map(
                    entry -> {
                      var factor = entry.getValue();
                      return new RowPreview.OriginalFactor(
                          factor.canonicalKey(),
                          factor.unit().name(),
                          factor.address().sheet(),
                          factor.address().cell(),
                          rule.compiled().sourceInputs().get(entry.getKey()),
                          result.inputs().get(entry.getKey()));
                    })
                .toList());
        row.setSystemTaxExcludedPrice(result.priceExcludingTax());
        row.setSystemTaxIncludedPrice(
            rule.taxIncluded() ? result.sourceResult() : result.sourceResult().multiply(VAT));
        row.setTaxExcludedDifference(
            row.getSystemTaxExcludedPrice().subtract(row.getExcelTaxExcludedPrice()));
        row.setTaxIncludedDifference(
            row.getSystemTaxIncludedPrice().subtract(row.getExcelTaxIncludedPrice()));
        row.setImportable(true);
        row.setMessage(
            "原输入核对通过；复算使用财务基价 "
                + financial.months().sourceMonth()
                + " / "
                + financial.financial().scope().schemeCode());
      } catch (IllegalArgumentException issue) {
        error(preview, command, rule.sheet(), rule.row(), key.materialCode(), issue.getMessage());
        row.setMessage(issue.getMessage());
      }
    }
    preview.setBusinessRowCount(parsed.rules().size() + parsed.errors().size());
    preview.setMatchedRowCount(
        (int) preview.getRows().stream().filter(RowPreview::isImportable).count());
    preview.setFormulaConvertedCount(parsed.rules().size());
    preview.setFormulaMismatchCount(parsed.errors().size());
    preview.setFactorRowCount(factorCells.size());
    List<PriceGroup> groups = preview.getErrors().isEmpty()
        ? groupSources(parsed, selectedRows != null, command, preview) : List.of();
    preview.setCanConfirm(!groups.isEmpty() && preview.getErrors().isEmpty());
    if (!parsed.rules().isEmpty()) {
      preview.setImportDataSheetName(parsed.rules().getFirst().sheet());
      preview.setBusinessSheetName(parsed.rules().getFirst().sheet());
    }
    preview.setDetectionMessage("原稿实际公式已逐行解析；采购原输入仅供核对，公共因素使用已发布财务基价");
    Map<String, Object> financeVersions = new LinkedHashMap<>();
    financialByOrg.forEach(
        (org, context) ->
            financeVersions.put(
                org, List.of(context.financial().batchId(), context.financial().scope())));
    String inputVersionFingerprint =
        hash(
            List.of(
                preview.getFileSha256(),
                Objects.toString(command.getSourceFileName(), ""),
                scope,
                OriginalLinkedRuleSnapshot.VERSION,
                selectedRows == null ? List.of() : selectedRows.stream().sorted().toList()));
    preview.setPreviewFingerprint(
        hash(List.of(inputVersionFingerprint, previousIds, financeVersions, keysByOrg,
            parsed.rules().stream().map(Rule::identity).toList())));
    preview.setFinancial(financialByOrg);
    var sourceIds =
        previous.values().stream()
            .map(PriceLinkedItem::getSourceUploadBatchId)
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    var sameFileBatches =
        sourceIds.isEmpty()
            ? java.util.Set.<Long>of()
            : batches.selectBatchIds(sourceIds).stream()
                .filter(batch -> preview.getFileSha256().equals(batch.getFileSha256()))
                .map(FactorUploadBatch::getId)
                .collect(java.util.stream.Collectors.toSet());
    boolean replay =
        !parsed.rules().isEmpty()
            && parsed.rules().stream()
                .allMatch(
                    rule -> {
                      var prior = previous.get(rule.identity().identityKey());
                      return prior != null
                          && sameFileBatches.contains(prior.getSourceUploadBatchId());
                    });
    if (replay && selectedRows == null) {
      // 同一原件曾经由旧版或月调价导入时，来源可能还是统一的“供管部原稿”。
      record Origin(Long batch, String sheet, Integer row, String source) {}
      var stored = versions.stream().filter(item -> sameFileBatches.contains(item.getSourceUploadBatchId()))
          .map(item -> new Origin(item.getSourceUploadBatchId(), item.getSourceSheetName(),
              item.getSourceRowNumber(), item.getSourceName()))
          .collect(java.util.stream.Collectors.toSet());
      replay = preview.isCanConfirm() && groups.stream().allMatch(group -> {
        Rule rule = group.rows().getFirst();
        var batch = previous.get(rule.identity().identityKey()).getSourceUploadBatchId();
        return stored.contains(new Origin(batch, rule.sheet(), rule.row(), group.sourceName()));
      });
    }
    for (var row : preview.getRows()) {
      row.setAction(
          replay ? "UNCHANGED" : previous.containsKey(row.getRuleIdentity()) ? "REVISION" : "NEW");
    }
    return new Prepared(preview, parsed.rules(), groups, replay, previous, inputVersionFingerprint, weights);
  }

  private List<PriceGroup> groupSources(OriginalLinkedWorkbookParser.ParsedWorkbook parsed, boolean folder,
      PriceLinkedImportCommand command, PriceLinkedType2ImportPreviewResponse preview) {
    var signatures = new com.sanhua.marketingcost.service.pricing.OriginalRuleSignature(json, new OriginalRangeRuleCalculator());
    Map<String, List<Rule>> sourceGroups = new LinkedHashMap<>();
    for (var rule : parsed.rules()) {
      String key = rule.identity().identityKey() + ":" + signatures.linked(rule);
      sourceGroups.computeIfAbsent(key, ignored -> new java.util.ArrayList<>()).add(rule);
    }
    var groups = new java.util.ArrayList<PriceGroup>();
    for (var rows : sourceGroups.values()) {
      String source = folder ? "供管部原稿" : rows.stream().map(parsed::sourceName).distinct()
          .collect(java.util.stream.Collectors.joining("；"));
      if (source.length() > 64) {
        var rule = rows.getLast();
        error(preview, command, rule.sheet(), rule.row(), rule.identity().materialCode(),
            "同料号同一价格规则的来源合并后超过64个字，请精简用途");
      }
      groups.add(new PriceGroup(rows, source));
    }
    return groups;
  }

  private static String sourceError(String source) {
    if (source == null) return "缺少必填的「来源」列，请在物料主表增加该列并逐行填写用途";
    if (source.isBlank()) return "来源必填，请说明本行料号的用途";
    if (source.length() > 64) return "来源最多填写64个字，请精简本行用途";
    if (source.codePoints().anyMatch(Character::isSupplementaryCodePoint))
      return "来源包含当前价表无法保存的特殊字符，请使用普通文字";
    return null;
  }

  /** 只合并表达式、动态因素绑定和税价口径相同的重复来源，不能按当前价格相等判定。 */
  private boolean sameCalculation(Rule first, Rule second) {
    return first.taxIncluded() == second.taxIncluded()
        && first.compiled().expression().equals(second.compiled().expression())
        && first.factors().equals(second.factors())
        && first.originalPrice().compareTo(second.originalPrice()) == 0;
  }

  private List<PriceLinkedItem> versions(Scope scope, boolean includeStaged) {
    return
        items.selectList(
            Wrappers.lambdaQuery(PriceLinkedItem.class)
                .eq(PriceLinkedItem::getBusinessUnitType, scope.businessUnit())
                .in(PriceLinkedItem::getOrgCode, scope.orgs())
                .eq(PriceLinkedItem::getPricingMonth, scope.month())
                .eq(PriceLinkedItem::getSourceKind, "PUBLIC")
                .in(PriceLinkedItem::getRuleStatus, includeStaged ? List.of("PUBLISHED", "STAGED","VOIDED") : List.of("PUBLISHED","VOIDED"))
                .isNotNull(PriceLinkedItem::getRuleIdentityKey)
                .orderByDesc(PriceLinkedItem::getRuleRevision));
  }

  private PriceItemImportResponse save(
      PriceLinkedImportCommand command, Scope scope, Prepared checked) {
    return save(command, scope, checked, "PUBLISHED");
  }

  private PriceItemImportResponse save(
      PriceLinkedImportCommand command, Scope scope, Prepared checked, String status) {
    var now = LocalDateTime.now();
    var revisions = com.sanhua.marketingcost.service.pricing.OriginalRuleRevisions.linked(items, scope.businessUnit(), scope.month());
    var groupRevisions = new java.util.HashMap<String, Integer>();
    Map<String, FactorUploadBatch> saved = new LinkedHashMap<>();
    for (String org : scope.orgs()) {
      var batch = new FactorUploadBatch();
      batch.setBatchNo("ORIGINAL-" + UUID.randomUUID());
      batch.setImportType("LINKED_ORIGINAL");
      batch.setImportPurpose("MATERIAL_RULE");
      batch.setBusinessUnitType(scope.businessUnit());
      batch.setPriceOrgCode(org);
      batch.setPriceMonth(scope.month());
      batch.setFileName(command.getSourceFileName());
      batch.setFileSha256(checked.preview().getFileSha256());
      batch.setContentHash(checked.preview().getPreviewFingerprint());
      batch.setParserVersion(OriginalLinkedPublicationSource.VERSION);
      batch.setSourceWorkbook(command.getFileBytes());
      var auth = SecurityContextHolder.getContext().getAuthentication();
      batch.setUploadedBy(auth == null ? "system" : auth.getName());
      batch.setStatus(status);
      batch.setLinkedRowCount(
          (int) checked.rules().stream().filter(r -> r.identity().orgCode().equals(org)).count());
      batch.setFactorRowCount(checked.preview().getFactorRowCount());
      batch.setLinkedSheetCount((int) checked.rules().stream()
          .filter(r -> r.identity().orgCode().equals(org)).map(Rule::sheet).distinct().count());
      batch.setErrorCount(0);
      batch.setWarningCount(0);
      batch.setStartedAt(now);
      batch.setFinishedAt(now);
      batch.setPublishedAt(status.equals("PUBLISHED") ? now : null);
      batch.setCreatedAt(now);
      batch.setUpdatedAt(now);
      batches.insert(batch);
      saved.put(org, batch);
    }
    for (var group : checked.groups()) {
      var sourceRows = group.rows();
      Rule rule = sourceRows.getFirst();
      var key = rule.identity();
      var batch = saved.get(key.orgCode());
      var item = new PriceLinkedItem();
      item.setBusinessUnitType(key.businessUnitType());
      item.setOrgCode(key.orgCode());
      item.setMaterialCode(key.materialCode());
      item.setMaterialName(rule.materialName());
      item.setSupplierCode(key.supplierCode());
      item.setSupplierName(key.supplierName());
      item.setSpecModel(key.specification());
      item.setUnit(key.unit());
      item.setPricingMonth(scope.month());
      item.setRuleIdentityKey(key.identityKey());
      int nextRevision = revisions.merge(key.identityKey(), 1, Integer::sum);
      int groupRevision = groupRevisions.computeIfAbsent(key.identityKey(), ignored -> nextRevision);
      item.setRuleRevision(nextRevision);
      item.setRuleStatus(status);
      item.setExpressionVersion(OriginalLinkedRuleSnapshot.VERSION);
      item.setSourceKind("PUBLIC");
      item.setOrderType("联动");
      item.setFormulaExpr(rule.compiled().expression());
      item.setTaxIncluded(rule.taxIncluded() ? 1 : 0);
      item.setSourceUploadBatchId(batch.getId());
      item.setSourceName(group.sourceName());
      item.setEffectiveFrom(java.time.YearMonth.parse(scope.month()).atDay(1));
      item.setSourceSheetName(rule.sheet());
      item.setSourceRowNumber(rule.row());
      item.setSourceFormulaCellRef(rule.cell());
      item.setSourceFormulaExpr(rule.sourceFormula());
      var weights = checked.weights().get(rule.sheet(), rule.row(), key.materialCode(), key.supplierCode());
      if (weights.blank() != null) item.setBlankWeight(weights.blank().grams());
      if (weights.net() != null) item.setNetWeight(weights.net().grams());
      item.setSourceInputSnapshotJson(
          com.sanhua.marketingcost.service.pricing.OriginalRuleGroups.withRevision(
              snapshots.write(sourceRows, checked.inputVersionFingerprint()), groupRevision));
      item.setManualPrice(rule.originalPrice());
      item.setSourceTaxIncludedPrice(
          rule.taxIncluded() ? rule.originalPrice() : rule.originalPrice().multiply(VAT));
      item.setSourceTaxExcludedPrice(
          rule.taxIncluded()
              ? rule.originalPrice().divide(VAT, MathContext.DECIMAL128)
              : rule.originalPrice());
      item.setDeleted(0);
      item.setCreatedAt(now);
      item.setUpdatedAt(now);
      items.insert(item);
    }
    return response(List.copyOf(saved.values()), false, checked.groups().size());
  }

  private PriceItemImportResponse response(
      List<FactorUploadBatch> publications, boolean replay, int ruleCount) {
    var batch = publications.getFirst();
    int rowCount = publications.stream().mapToInt(FactorUploadBatch::getLinkedRowCount).sum();
    var result = new PriceItemImportResponse();
    result.setSourceUploadBatchIds(publications.stream().map(FactorUploadBatch::getId).toList());
    result.setBatchId(batch.getBatchNo());
    result.setFactorUploadBatchId(batch.getId());
    result.setFileSha256(batch.getFileSha256());
    result.setTemplateType("ORIGINAL");
    result.setImportStatus("SUCCESS");
    result.setBusinessRowCount(rowCount);
    result.setLinkedCount(replay ? 0 : ruleCount);
    result.setLinkedVersionCreatedCount(replay ? 0 : ruleCount);
    result.setLinkedUnchangedSkippedCount(replay ? ruleCount : 0);
    return result;
  }

  private PriceItemImportResponse complete(PriceItemImportResponse response, Scope scope) {
    var generation = refreshEffectivePrices(scope);
    response.setEffectivePriceGeneratedCount(generation.generated());
    response.setEffectivePriceWaitingCount(generation.waitingRules());
    response.setEffectivePriceStatus(generation.waitingRules() > 0 ? "WAIT_FINANCE_BASE" : "READY");
    return response;
  }

  private com.sanhua.marketingcost.service.pricing.FinanceEffectivePriceService.Generation
      refreshEffectivePrices(Scope scope) {
    if(pendingState!=null) pendingState.changed(new com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingState.Change(java.util.Set.of("PRICE"),scope.businessUnit(),java.util.Set.of(),java.util.Set.of()));
    var generation =
        new com.sanhua.marketingcost.service.pricing.FinanceEffectivePriceService.Generation(
            0, 0, 0);
    for (String org : scope.orgs())
      generation = generation.plus(effectivePrices.generateScope(scope.businessUnit(), org));
    return generation;
  }

  private Scope scope(PriceLinkedImportCommand command) {
    return scope(command, null);
  }

  private Scope scope(PriceLinkedImportCommand command, java.util.Set<String> selectedRows) {
    if (command == null || command.getFileBytes().length == 0)
      throw new IllegalArgumentException("原稿文件不能为空");
    String current = BusinessUnitContext.getCurrentBusinessUnitType();
    String selected = command.getBusinessUnitType();
    if (selected == null || selected.isBlank()) selected = current;
    if (selected == null || selected.isBlank()) throw new IllegalArgumentException("业务单元不能为空");
    selected = selected.trim().toUpperCase(Locale.ROOT);
    if (current != null && !BusinessUnitContext.isAdmin() && !current.equalsIgnoreCase(selected))
      throw new IllegalArgumentException("不能为其他业务单元导入原稿");
    var orgs = parser.organizations(command.getFileBytes(), command.getPriceOrgCode(), selectedRows);
    var context =
        new FinanceFactorImportContext(
            selected, orgs.iterator().next(), command.getPricingMonth(), null, null);
    return new Scope(
        context.businessUnitType(),
        orgs.stream().sorted().toList(),
        FactorPriceScope.month(context.priceMonth()));
  }

  private void error(
      PriceLinkedType2ImportPreviewResponse preview,
      PriceLinkedImportCommand command,
      String sheet,
      Integer row,
      String material,
      String message) {
    var error = new PriceItemImportResponse.ErrorRow(row, material, "联动", message);
    error.setSourceWorkbookName(command.getSourceFileName());
    error.setSourceSheetName(sheet);
    error.setErrorStage("ORIGINAL_PRECHECK");
    error.setErrorCode("ORIGINAL_RULE_INVALID");
    preview.getErrors().add(error);
  }

  private String hash(Object value) {
    try {
      return PriceLinkedImportFileDigest.sha256(json.writeValueAsBytes(value));
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("无法计算原稿预检版本", error);
    }
  }

  private record Scope(String businessUnit, List<String> orgs, String month) {}

  private record PriceGroup(List<Rule> rows, String sourceName) {}

  private record Prepared(
      PriceLinkedType2ImportPreviewResponse preview,
      List<Rule> rules,
      List<PriceGroup> groups,
      boolean replay,
      Map<String, PriceLinkedItem> previous,
      String inputVersionFingerprint,
      com.sanhua.marketingcost.formula.workbook.OriginalQuoteWeightColumns.Index weights) {}
}
