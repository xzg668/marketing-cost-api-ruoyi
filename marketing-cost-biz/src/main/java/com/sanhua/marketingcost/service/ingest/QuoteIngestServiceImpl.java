package com.sanhua.marketingcost.service.ingest;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.ingest.QuoteIngestRequest;
import com.sanhua.marketingcost.dto.ingest.QuoteIngestResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteNormalizedDocument;
import com.sanhua.marketingcost.dto.ingest.QuoteNormalizedExtraFee;
import com.sanhua.marketingcost.dto.ingest.QuoteNormalizedExtraField;
import com.sanhua.marketingcost.dto.ingest.QuoteNormalizedHeader;
import com.sanhua.marketingcost.dto.ingest.QuoteNormalizedItem;
import com.sanhua.marketingcost.dto.ingest.QuoteValidationError;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.service.costing.OemProductDefaults;
import com.sanhua.marketingcost.entity.OaFormExtraFee;
import com.sanhua.marketingcost.entity.OaFormHeaderExtraField;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.OaFormItemExtraField;
import com.sanhua.marketingcost.entity.QuoteBomStatus;
import com.sanhua.marketingcost.entity.QuoteIngestLog;
import com.sanhua.marketingcost.enums.QuoteBomStatusCode;
import com.sanhua.marketingcost.enums.QuoteIngestStatus;
import com.sanhua.marketingcost.mapper.OaFormExtraFeeMapper;
import com.sanhua.marketingcost.mapper.OaFormHeaderExtraFieldMapper;
import com.sanhua.marketingcost.mapper.OaFormItemExtraFieldMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteBomStatusMapper;
import com.sanhua.marketingcost.service.QuoteCostRunVersionInvalidationService;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class QuoteIngestServiceImpl implements QuoteIngestService {
  private static final String SCOPE_ITEM = "ITEM";

  private final QuoteNormalizeService quoteNormalizeService;
  private final QuoteIngestLogService quoteIngestLogService;
  private final OemProductDefaults oemDefaults;
  private final OaFormMapper oaFormMapper;
  private final OaFormItemMapper oaFormItemMapper;
  private final OaFormExtraFeeMapper oaFormExtraFeeMapper;
  private final OaFormHeaderExtraFieldMapper oaFormHeaderExtraFieldMapper;
  private final OaFormItemExtraFieldMapper oaFormItemExtraFieldMapper;
  private final QuoteBomStatusMapper quoteBomStatusMapper;
  private final QuoteCostRunVersionInvalidationService versionInvalidationService;
  private final ObjectMapper objectMapper;
  private final QuoteBomContextResolver quoteBomContextResolver;
  private final JdbcTemplate jdbc;

  public QuoteIngestServiceImpl(
      QuoteNormalizeService quoteNormalizeService,
      QuoteIngestLogService quoteIngestLogService,
      OemProductDefaults oemDefaults,
      OaFormMapper oaFormMapper,
      OaFormItemMapper oaFormItemMapper,
      OaFormExtraFeeMapper oaFormExtraFeeMapper,
      OaFormHeaderExtraFieldMapper oaFormHeaderExtraFieldMapper,
      OaFormItemExtraFieldMapper oaFormItemExtraFieldMapper,
      QuoteBomStatusMapper quoteBomStatusMapper,
      QuoteCostRunVersionInvalidationService versionInvalidationService,
      ObjectMapper objectMapper,
      QuoteBomContextResolver quoteBomContextResolver,
      JdbcTemplate jdbc) {
    this.quoteNormalizeService = quoteNormalizeService;
    this.quoteIngestLogService = quoteIngestLogService;
    this.oemDefaults = oemDefaults;
    this.oaFormMapper = oaFormMapper;
    this.oaFormItemMapper = oaFormItemMapper;
    this.oaFormExtraFeeMapper = oaFormExtraFeeMapper;
    this.oaFormHeaderExtraFieldMapper = oaFormHeaderExtraFieldMapper;
    this.oaFormItemExtraFieldMapper = oaFormItemExtraFieldMapper;
    this.quoteBomStatusMapper = quoteBomStatusMapper;
    this.versionInvalidationService = versionInvalidationService;
    this.objectMapper = objectMapper;
    this.quoteBomContextResolver = quoteBomContextResolver;
    this.jdbc = jdbc;
  }

  @Override
  @Transactional
  public QuoteIngestResponse ingest(QuoteIngestRequest request) {
    return ingestDocument(request, false, null);
  }

  @Override
  @Transactional
  public QuoteIngestResponse ingestFromOa(QuoteIngestRequest request) {
    return ingestDocument(request, true, null);
  }

  @Override
  @Transactional
  public QuoteIngestResponse updateFromOa(QuoteIngestRequest request, OaForm form,
      boolean headerChanged, Set<String> changedLines) {
    return ingestDocument(request, true, new OaRevision(form, headerChanged, changedLines));
  }

  private record OaRevision(OaForm form, boolean headerChanged, Set<String> changedLines) {}

  private QuoteIngestResponse ingestDocument(
      QuoteIngestRequest request, boolean oaSource, OaRevision revision) {
    String requestId = resolveRequestId(request);
    String idempotencyKey = resolveIdempotencyKey(request);
    String payloadJson = toJson(request);
    String payloadHash = sha256(payloadJson);
    QuoteNormalizedDocument normalized = quoteNormalizeService.normalize(request);
    String normalizedJson = toJson(normalized);

    QuoteIngestLog existingLog = quoteIngestLogService.findByIdempotencyKey(idempotencyKey);
    if (existingLog != null && payloadHash.equals(existingLog.getPayloadHash())) {
      return duplicateResponse(existingLog, normalized);
    }

    QuoteIngestLog log =
        existingLog == null
            ? quoteIngestLogService.createReceived(
                request,
                normalized,
                requestId,
                idempotencyKey,
                payloadHash,
                payloadJson,
                normalizedJson)
            : existingLog;
    if (existingLog != null) {
      quoteIngestLogService.refreshReceived(
          log, request, normalized, requestId, payloadHash, payloadJson, normalizedJson);
    }

    if (normalized.getErrors() != null && !normalized.getErrors().isEmpty()) {
      quoteIngestLogService.markRejected(log, normalized, "接入校验失败");
      return rejectedResponse(log, normalized, "接入校验失败");
    }

    String oaNo = resolveOaNo(normalized.getHeader(), request);
    if (revision != null) {
      applyOaRevision(revision, normalized, log.getId());
      quoteIngestLogService.markImported(log, normalized, revision.form().getId(), oaNo);
      return importedResponse(log, normalized, revision.form());
    }
    OaForm existingForm = oaSource ? null : findExistingForm(oaNo, request);
    if (!oaSource
        && existingForm != null
        && oaFormMapper.countOaSourceBindings(existingForm.getId()) > 0) {
      normalized
          .getErrors()
          .add(
              new QuoteValidationError(
                  "oaNo", "OA_SOURCE_MANAGED", "该报价已绑定 OA 正式需求，不能重新导入覆盖或替换产品行"));
      quoteIngestLogService.markRejected(log, normalized, "OA 来源单据禁止重新导入覆盖");
      return rejectedResponse(log, normalized, "OA 来源单据禁止重新导入覆盖");
    }
    // 已核算单据已经进入成本核算链路，重新接入会改写核算上下文，所以默认拒绝覆盖关键字段。
    if (!oaSource && isCalculated(existingForm)) {
      normalized
          .getErrors()
          .add(new QuoteValidationError("oaNo", "CALCULATED_FORM_LOCKED", "单据已核算，默认禁止通过接入覆盖关键字段"));
      quoteIngestLogService.markRejected(log, normalized, "单据已核算，拒绝覆盖");
      return rejectedResponse(log, normalized, "单据已核算，拒绝覆盖");
    }

    boolean oaCuChanged =
        existingForm != null
            && differentAmount(
                existingForm.getCopperPrice(), normalized.getHeader().getCopperPrice());
    OaForm form = upsertOaForm(existingForm, normalized.getHeader(), oaNo, log.getId());
    if (oaCuChanged) {
      versionInvalidationService.invalidateByOaCu(form.getOaNo());
    }
    if (existingForm != null) clearExistingDetails(form.getId());
    ItemInsertResult itemInsertResult = insertItems(form, normalized);
    insertExtraFees(form, normalized, itemInsertResult.itemIdMap(), log.getId());
    insertExtraFields(form, normalized, itemInsertResult.itemIdMap(), log.getId());
    insertBomStatuses(form, normalized, itemInsertResult.itemIdsByPosition());

    quoteIngestLogService.markImported(log, normalized, form.getId(), form.getOaNo());
    return importedResponse(log, normalized, form);
  }

  private OaForm upsertOaForm(
      OaForm existing, QuoteNormalizedHeader header, String oaNo, Long logId) {
    OaForm form = existing == null ? new OaForm() : existing;
    form.setOaNo(oaNo);
    applySourceHeader(form, header, logId);
    if (!StringUtils.hasText(form.getCalcStatus())) {
      form.setCalcStatus("未核算");
    }
    if (existing == null) {
      form.setCreatedAt(LocalDateTime.now());
      oaFormMapper.insert(form);
    } else {
      oaFormMapper.updateById(form);
    }
    return form;
  }

  private void applySourceHeader(OaForm form, QuoteNormalizedHeader header, Long logId) {
    form.setSourceType(header.getSourceType());
    form.setSourceSystem(header.getSourceSystem());
    form.setExternalFormNo(header.getExternalFormNo());
    form.setProcessCode(header.getProcessCode());
    form.setProcessName(header.getProcessName());
    form.setQuoteScenario(header.getQuoteScenario());
    form.setClassificationStatus(header.getClassificationStatus());
    form.setBusinessUnitType(header.getBusinessUnitType());
    form.setAccountingPeriodMonth(header.getAccountingPeriodMonth());
    form.setFormType(header.getFormType());
    form.setApplyDate(header.getApplyDate());
    form.setCustomer(header.getCustomer());
    form.setApplicantUnit(header.getApplicantUnit());
    form.setSourceCompany(header.getSourceCompany());
    form.setSourceBusinessDivision(header.getSourceBusinessDivision());
    form.setExpenseProductCategory(header.getExpenseProductCategory());
    form.setApplicantDept(header.getApplicantDept());
    form.setApplicantOffice(header.getApplicantOffice());
    form.setApplicantName(header.getApplicantName());
    form.setUrgency(header.getUrgency());
    form.setProductAttr(header.getProductAttr());
    form.setPriceLinkMode(header.getPriceLinkMode());
    form.setOverseasSalesMode(header.getOverseasSalesMode());
    form.setTradeTerms(header.getTradeTerms());
    form.setExchangeRate(header.getExchangeRate());
    form.setCopperPrice(header.getCopperPrice());
    form.setZincPrice(header.getZincPrice());
    form.setAluminumPrice(header.getAluminumPrice());
    form.setSteelPrice(header.getSteelPrice());
    form.setSilverPrice(header.getSilverPrice());
    form.setGoldPrice(header.getGoldPrice());
    form.setSus304Price(header.getSus304Price());
    form.setSus316lPrice(header.getSus316lPrice());
    form.setBoardTender(header.getBoardTender());
    form.setOtherMaterial(header.getOtherMaterial());
    form.setBaseShipping(header.getBaseShipping());
    form.setSaleLink(header.getSaleLink());
    form.setRemark(header.getRemark());
    form.setIngestLogId(logId);
    form.setUpdatedAt(LocalDateTime.now());
  }

  /** 只有未核算历史单重新导入才替换明细；新单不删除空范围，避免并发插入间隙锁冲突。 */
  private void clearExistingDetails(Long formId) {
    clearSourceExtraFields(formId);
    quoteBomStatusMapper.delete(
        Wrappers.lambdaQuery(QuoteBomStatus.class).eq(QuoteBomStatus::getOaFormId, formId));
    oaFormItemMapper.delete(
        Wrappers.lambdaQuery(OaFormItem.class).eq(OaFormItem::getOaFormId, formId));
  }

  private void clearSourceExtraFields(Long formId) {
    oaFormExtraFeeMapper.delete(
        Wrappers.lambdaQuery(OaFormExtraFee.class).eq(OaFormExtraFee::getOaFormId, formId));
    oaFormHeaderExtraFieldMapper.delete(
        Wrappers.lambdaQuery(OaFormHeaderExtraField.class)
            .eq(OaFormHeaderExtraField::getOaFormId, formId));
    oaFormItemExtraFieldMapper.delete(
        Wrappers.lambdaQuery(OaFormItemExtraField.class)
            .eq(OaFormItemExtraField::getOaFormId, formId));
  }

  private void applyOaRevision(OaRevision revision, QuoteNormalizedDocument document, Long logId) {
    OaForm form = revision.form();
    String previousFormUnit = form.getBusinessUnitType();
    String previousCustomer = quoteBomContextResolver.resolveCustomer(form, null).value();
    if (revision.headerChanged()) {
      applySourceHeader(form, document.getHeader(), logId);
      oaFormMapper.updateOaSourceHeader(form);
    } else {
      oaFormMapper.update(null, Wrappers.<OaForm>lambdaUpdate()
          .eq(OaForm::getId, form.getId()).set(OaForm::getIngestLogId, logId)
          .set(OaForm::getUpdatedAt, LocalDateTime.now()));
    }
    boolean customerChanged = !Objects.equals(previousCustomer,
        quoteBomContextResolver.resolveCustomer(form, null).value());
    Map<String, OaFormItem> prior = new LinkedHashMap<>();
    for (var row : oaFormItemMapper.lockOaSourceItems(form.getId())) {
      prior.put(row.getExternalLineId(), row);
    }
    Map<String, Long> itemIds = new HashMap<>();
    List<OaFormItem> added = new ArrayList<>();
    boolean needsCosting = revision.headerChanged();
    for (var source : document.getItems()) {
      var item = prior.remove(source.getExternalLineId());
      if (item == null) {
        item = new OaFormItem();
        item.setOaFormId(form.getId());
        applySourceItem(item, source);
        item.setCreatedAt(LocalDateTime.now());
        oaFormItemMapper.insert(item);
        added.add(item);
        insertBomStatus(form, source, item.getId());
        needsCosting = true;
      } else {
        needsCosting |= reviseOaItem(form, item, source, revision, customerChanged, previousFormUnit);
      }
      itemIds.put(itemKey(source.getExternalLineId(), source.getSeq()), item.getId());
    }
    oemDefaults.applyToNewItems(form, added);
    for (var removed : prior.values()) {
      if (Integer.valueOf(1).equals(removed.getDeleted())) continue;
      markOaInputChanged(removed.getId(), null);
      retireTechnicalTask(removed.getId());
      oaFormItemMapper.deleteById(removed.getId());
      needsCosting = true;
    }
    if (needsCosting) {
      oaFormMapper.update(null, Wrappers.<OaForm>lambdaUpdate().eq(OaForm::getId, form.getId())
          .set(OaForm::getCalcStatus, "待核算"));
    }
    clearSourceExtraFields(form.getId());
    insertExtraFees(form, document, itemIds, logId);
    insertExtraFields(form, document, itemIds, logId);
  }

  private boolean reviseOaItem(OaForm form, OaFormItem item, QuoteNormalizedItem source,
      OaRevision revision, boolean customerChanged, String previousFormUnit) {
    boolean restored = Integer.valueOf(1).equals(item.getDeleted());
    String previousCode = QuoteProductIdentityUtils.resolveCostingCode(item);
    String previousUnit = OemProductDefaults.Product.unitOf(previousFormUnit, item);
    String previousMethod = quoteBomContextResolver.normalizePackageMethod(item.getPackageMethod());
    boolean sourceChanged = restored || revision.changedLines().contains(source.getExternalLineId());
    if (sourceChanged || revision.headerChanged()) {
      applySourceItem(item, source);
      oaFormItemMapper.updateOaSourceItem(item);
    } else if (!Objects.equals(item.getSeq(), source.getSeq())) {
      oaFormItemMapper.update(null, Wrappers.<OaFormItem>lambdaUpdate()
          .eq(OaFormItem::getId, item.getId()).set(OaFormItem::getSeq, source.getSeq())
          .set(OaFormItem::getUpdatedAt, LocalDateTime.now()));
    }
    String code = QuoteProductIdentityUtils.resolveCostingCode(item);
    boolean identityChanged = !Objects.equals(previousCode, code);
    // 同一外部行更换产品后，不能把上一产品的 OEM 免收选择带到新料号。
    if (identityChanged || !Objects.equals(previousUnit, OemProductDefaults.Product.unitOf(form.getBusinessUnitType(), item))) {
      oemDefaults.replaceProduct(form, item);
    }
    if (identityChanged) retireTechnicalTask(item.getId());
    if (restored || identityChanged || customerChanged
        || !Objects.equals(previousMethod, quoteBomContextResolver.normalizePackageMethod(item.getPackageMethod()))) {
      quoteBomStatusMapper.delete(Wrappers.<QuoteBomStatus>lambdaQuery()
          .eq(QuoteBomStatus::getOaFormItemId, item.getId()));
      insertBomStatus(form, source, item.getId());
    }
    if (!sourceChanged && !revision.headerChanged()) return false;
    markOaInputChanged(item.getId(), code);
    return true;
  }

  private void markOaInputChanged(long itemId, String code) {
    jdbc.update("""
        UPDATE lp_quote_costing_workspace SET workspace_status='STALE', current_step='QUOTE_BOM',
          product_code=COALESCE(?,product_code), stale_reason_code='OA_REQUIREMENT_UPDATED',
          last_error_step=NULL,last_error_code=NULL,last_error_message=NULL,
          lock_version=lock_version+1,updated_at=NOW(3)
        WHERE oa_form_item_id=?
        """, code, itemId);
    jdbc.update("UPDATE oa_form_item SET calc_status='待核算' WHERE id=?", itemId);
  }

  /** 产品退出当前需求时归档活动任务，冻结资料和人员收发历史保留。 */
  private void retireTechnicalTask(long itemId) {
    var tasks = jdbc.queryForList("""
        SELECT id FROM lp_quote_tech_task WHERE oa_form_item_id=? AND active_flag=1 ORDER BY id FOR UPDATE
        """, Long.class, itemId);
    for (Long taskId : tasks) {
      jdbc.update("""
          UPDATE lp_quote_tech_product SET active_flag=0,active_lock_key=NULL,
            row_version=row_version+1,updated_at=NOW(3) WHERE task_id=? AND active_flag=1
          """, taskId);
      jdbc.update("""
          UPDATE lp_quote_tech_task SET active_flag=0,active_lock_key=NULL,
            task_status='CANCELLED',task_version=task_version+1,updated_at=NOW(3) WHERE id=?
          """, taskId);
    }
  }

  private ItemInsertResult insertItems(OaForm form, QuoteNormalizedDocument normalized) {
    Map<String, Long> itemIdMap = new HashMap<>();
    List<Long> itemIdsByPosition = new ArrayList<>();
    List<OaFormItem> inserted = new ArrayList<>();
    for (QuoteNormalizedItem source : normalized.getItems()) {
      OaFormItem item = new OaFormItem();
      item.setOaFormId(form.getId());
      applySourceItem(item, source);
      item.setCreatedAt(LocalDateTime.now());
      oaFormItemMapper.insert(item);
      itemIdMap.put(itemKey(source.getExternalLineId(), source.getSeq()), item.getId());
      itemIdsByPosition.add(item.getId());
      inserted.add(item);
    }
    oemDefaults.applyToNewItems(form, inserted);
    return new ItemInsertResult(itemIdMap, itemIdsByPosition);
  }

  private void applySourceItem(OaFormItem item, QuoteNormalizedItem source) {
    item.setExternalLineId(source.getExternalLineId());
    item.setSeq(source.getSeq());
    item.setProductName(source.getProductName());
    item.setCustomerDrawing(source.getCustomerDrawing());
    item.setCustomerCode(source.getCustomerCode());
    item.setMaterialNo(source.getMaterialNo());
    item.setSunlModel(source.getSunlModel());
    item.setSpec(source.getSpec());
    item.setProductAttr(source.getProductAttr());
    item.setBusinessType(source.getBusinessType());
    item.setFirstQuoteFlag(booleanToTinyint(source.getFirstQuoteFlag()));
    item.setCertificationRequired(booleanToTinyint(source.getCertificationRequired()));
    item.setOriginCountry(source.getOriginCountry());
    item.setTechnicianName(source.getTechnicianName());
    item.setPackageType(source.getPackageType());
    item.setPackageMethod(source.getPackageMethod());
    item.setPackageComponentCode(source.getPackageComponentCode());
    item.setPackageQty(source.getPackageQty());
    item.setShippingFee(source.getShippingFee());
    item.setSupportQty(source.getSupportQty());
    item.setAnnualVolume(source.getAnnualVolume());
    item.setProjectNo(source.getProjectNo());
    item.setProductStatus(source.getProductStatus());
    item.setScrapRate(source.getScrapRate());
    item.setUnitLaborCost(source.getUnitLaborCost());
    item.setTotalWithShip(source.getTotalWithShip());
    item.setTotalNoShip(source.getTotalNoShip());
    item.setMaterialCost(source.getMaterialCost());
    item.setLaborCost(source.getLaborCost());
    item.setManufacturingCost(source.getManufacturingCost());
    item.setManagementCost(source.getManagementCost());
    item.setValidMonth(source.getValidMonth());
    item.setSus304WeightG(source.getSus304WeightG());
    item.setSus316WeightG(source.getSus316WeightG());
    item.setCopperWeightG(source.getCopperWeightG());
    item.setClassificationStatus(source.getClassificationStatus());
    item.setBusinessUnitType(source.getBusinessUnitType());
    item.setValidDate(source.getValidDate());
    item.setUpdatedAt(LocalDateTime.now());
  }

  private void insertExtraFees(
      OaForm form, QuoteNormalizedDocument normalized, Map<String, Long> itemIdMap, Long logId) {
    int fallback = 1;
    for (QuoteNormalizedExtraFee source : normalized.getExtraFees()) {
      OaFormExtraFee fee = new OaFormExtraFee();
      fee.setOaFormId(form.getId());
      fee.setOaFormItemId(itemIdMap.get(itemKey(source.getExternalLineId(), source.getItemSeq())));
      fee.setFeeScope(source.getScope());
      fee.setBusinessUnitType(form.getBusinessUnitType());
      fee.setFeeCode(defaultCode(source.getFeeCode(), "FEE_" + fallback++));
      fee.setFeeName(defaultCode(source.getFeeName(), fee.getFeeCode()));
      fee.setFeeCategory(source.getFeeCategory());
      fee.setAmount(source.getAmount());
      fee.setUnit(source.getUnit());
      fee.setRemark(source.getRemark());
      fee.setSourceType("INGEST");
      fee.setSourceFieldName(source.getSourceFieldName());
      fee.setSourceFieldPath(source.getSourceFieldPath());
      fee.setIngestLogId(logId);
      fee.setCreatedAt(LocalDateTime.now());
      fee.setUpdatedAt(LocalDateTime.now());
      oaFormExtraFeeMapper.insert(fee);
    }
  }

  private void insertExtraFields(
      OaForm form, QuoteNormalizedDocument normalized, Map<String, Long> itemIdMap, Long logId) {
    // OA 原始表单扩展字段按 HEADER/ITEM 粒度分表落库，旧混合表仅保留历史兼容。
    int fallback = 1;
    for (QuoteNormalizedExtraField source : normalized.getExtraFields()) {
      String fieldCode = defaultCode(source.getFieldCode(), "FIELD_" + fallback++);
      if (SCOPE_ITEM.equals(source.getScope())) {
        insertItemExtraField(form, source, itemIdMap, logId, fieldCode);
      } else {
        insertHeaderExtraField(form, source, logId, fieldCode);
      }
    }
  }

  private void insertHeaderExtraField(
      OaForm form, QuoteNormalizedExtraField source, Long logId, String fieldCode) {
    OaFormHeaderExtraField field = new OaFormHeaderExtraField();
    field.setOaFormId(form.getId());
    field.setBusinessUnitType(defaultCode(form.getBusinessUnitType(), ""));
    field.setFieldCode(fieldCode);
    field.setFieldName(defaultCode(source.getFieldName(), field.getFieldCode()));
    applyExtraFieldValue(field, source);
    field.setSourceFieldName(source.getSourceFieldName());
    field.setSourceFieldPath(source.getSourceFieldPath());
    field.setIngestLogId(logId);
    field.setCreatedAt(LocalDateTime.now());
    field.setUpdatedAt(LocalDateTime.now());
    oaFormHeaderExtraFieldMapper.insert(field);
  }

  private void insertItemExtraField(
      OaForm form,
      QuoteNormalizedExtraField source,
      Map<String, Long> itemIdMap,
      Long logId,
      String fieldCode) {
    Long itemId = itemIdMap.get(itemKey(source.getExternalLineId(), source.getItemSeq()));
    if (itemId == null) {
      throw new QuoteIngestException("产品行扩展字段无法匹配产品行: " + fieldCode);
    }
    OaFormItemExtraField field = new OaFormItemExtraField();
    field.setOaFormId(form.getId());
    field.setOaFormItemId(itemId);
    field.setBusinessUnitType(defaultCode(form.getBusinessUnitType(), ""));
    field.setFieldCode(fieldCode);
    field.setFieldName(defaultCode(source.getFieldName(), field.getFieldCode()));
    applyExtraFieldValue(field, source);
    field.setSourceFieldName(source.getSourceFieldName());
    field.setSourceFieldPath(source.getSourceFieldPath());
    field.setIngestLogId(logId);
    field.setCreatedAt(LocalDateTime.now());
    field.setUpdatedAt(LocalDateTime.now());
    oaFormItemExtraFieldMapper.insert(field);
  }

  private void applyExtraFieldValue(
      OaFormHeaderExtraField field, QuoteNormalizedExtraField source) {
    field.setFieldValue(source.getFieldValue());
    field.setFieldValueNumber(source.getFieldValueNumber());
    field.setFieldValueDate(source.getFieldValueDate());
    field.setValueType(defaultCode(source.getValueType(), "TEXT"));
  }

  private void applyExtraFieldValue(OaFormItemExtraField field, QuoteNormalizedExtraField source) {
    field.setFieldValue(source.getFieldValue());
    field.setFieldValueNumber(source.getFieldValueNumber());
    field.setFieldValueDate(source.getFieldValueDate());
    field.setValueType(defaultCode(source.getValueType(), "TEXT"));
  }

  private void insertBomStatuses(
      OaForm form, QuoteNormalizedDocument normalized, List<Long> itemIdsByPosition) {
    for (int index = 0; index < normalized.getItems().size(); index++) {
      insertBomStatus(form, normalized.getItems().get(index), itemIdsByPosition.get(index));
    }
  }

  private void insertBomStatus(OaForm form, QuoteNormalizedItem source, Long itemId) {
    // 原单可先保存缺识别资料的行；不能创建没有产品身份的 BOM 检查记录。
    if (QuoteProductIdentityUtils.resolveCostingCode(
            source.getMaterialNo(), source.getSunlModel(), source.getCustomerDrawing())
        == null) return;
    QuoteBomStatus status = new QuoteBomStatus();
    status.setOaFormId(form.getId());
    status.setOaFormItemId(itemId);
    status.setOaNo(form.getOaNo());
    status.setProductCode(
        QuoteProductIdentityUtils.resolveCostingCode(
            source.getMaterialNo(), source.getSunlModel(), source.getCustomerDrawing()));
    status.setProductModel(source.getSunlModel());
    status.setCustomerCode(quoteBomContextResolver.resolveCustomer(form, null).value());
    status.setPackageType(source.getPackageType());
    status.setPackageMethod(
        quoteBomContextResolver.normalizePackageMethod(source.getPackageMethod()));
    status.setCostPeriodMonth(quoteBomContextResolver.resolveCostPeriodMonth(form));
    status.setTechnicianName(source.getTechnicianName());
    status.setBomStatus(
        StringUtils.hasText(source.getMaterialNo())
            ? QuoteBomStatusCode.NOT_CHECKED.getCode()
            : QuoteBomStatusCode.NO_BOM.getCode());
    status.setCreatedAt(LocalDateTime.now());
    status.setUpdatedAt(LocalDateTime.now());
    quoteBomStatusMapper.insert(status);
  }

  private record ItemInsertResult(Map<String, Long> itemIdMap, List<Long> itemIdsByPosition) {}

  private OaForm findExistingForm(String oaNo, QuoteIngestRequest request) {
    if (StringUtils.hasText(oaNo)) {
      OaForm byOaNo =
          oaFormMapper.selectOne(
              Wrappers.lambdaQuery(OaForm.class).eq(OaForm::getOaNo, oaNo.trim()));
      if (byOaNo != null) {
        return byOaNo;
      }
    }
    if (request != null
        && StringUtils.hasText(request.getSourceType())
        && StringUtils.hasText(request.getExternalFormNo())) {
      return oaFormMapper.selectOne(
          Wrappers.lambdaQuery(OaForm.class)
              .eq(OaForm::getSourceType, request.getSourceType().trim())
              .eq(OaForm::getExternalFormNo, request.getExternalFormNo().trim()));
    }
    return null;
  }

  private QuoteIngestResponse importedResponse(
      QuoteIngestLog log, QuoteNormalizedDocument normalized, OaForm form) {
    QuoteIngestResponse response = baseResponse(log, normalized);
    response.setAccepted(true);
    response.setOaFormId(form.getId());
    response.setOaNo(form.getOaNo());
    response.setIngestStatus(log.getIngestStatus());
    return response;
  }

  private QuoteIngestResponse duplicateResponse(
      QuoteIngestLog log, QuoteNormalizedDocument normalized) {
    QuoteIngestResponse response = baseResponse(log, normalized);
    response.setAccepted(true);
    response.setOaNo(log.getOaNo());
    response.setIngestStatus(log.getIngestStatus());
    return response;
  }

  private QuoteIngestResponse rejectedResponse(
      QuoteIngestLog log, QuoteNormalizedDocument normalized, String message) {
    QuoteIngestResponse response = baseResponse(log, normalized);
    response.setAccepted(false);
    response.setIngestStatus(QuoteIngestStatus.REJECTED.getCode());
    if (response.getErrors().isEmpty()) {
      response.getErrors().add(new QuoteValidationError("$", "INGEST_REJECTED", message));
    }
    return response;
  }

  private QuoteIngestResponse baseResponse(QuoteIngestLog log, QuoteNormalizedDocument normalized) {
    QuoteNormalizedHeader header = normalized == null ? null : normalized.getHeader();
    QuoteIngestResponse response = new QuoteIngestResponse();
    response.setIngestLogId(log == null ? null : log.getId());
    response.setRequestId(log == null ? null : log.getRequestId());
    response.setIdempotencyKey(log == null ? null : log.getIdempotencyKey());
    response.setSourceType(header == null ? null : header.getSourceType());
    response.setExternalFormNo(header == null ? null : header.getExternalFormNo());
    response.setOaNo(header == null ? null : header.getOaNo());
    response.setProcessCode(header == null ? null : header.getProcessCode());
    response.setQuoteScenario(header == null ? null : header.getQuoteScenario());
    response.setClassificationStatus(header == null ? null : header.getClassificationStatus());
    response.setItemCount(
        normalized == null || normalized.getItems() == null ? 0 : normalized.getItems().size());
    response.setErrors(
        normalized == null || normalized.getErrors() == null
            ? new ArrayList<>()
            : new ArrayList<>(normalized.getErrors()));
    response.setWarnings(
        normalized == null || normalized.getWarnings() == null
            ? new ArrayList<>()
            : new ArrayList<>(normalized.getWarnings()));
    return response;
  }

  private String resolveRequestId(QuoteIngestRequest request) {
    if (request != null && StringUtils.hasText(request.getRequestId())) {
      return request.getRequestId().trim();
    }
    return "QI-" + UUID.randomUUID();
  }

  private String resolveIdempotencyKey(QuoteIngestRequest request) {
    if (request != null && StringUtils.hasText(request.getIdempotencyKey())) {
      return request.getIdempotencyKey().trim();
    }
    // 幂等键使用来源 + 外部单号 + 版本；Excel 与未来泛微都会适配成同一 DTO，避免同一外部单据重复入库。
    String sourceType =
        request == null ? "UNKNOWN" : defaultCode(request.getSourceType(), "UNKNOWN");
    String formNo =
        request == null
            ? "UNKNOWN"
            : defaultCode(coalesce(request.getExternalFormNo(), request.getOaNo()), "UNKNOWN");
    String version = request == null ? "1" : defaultCode(request.getVersion(), "1");
    return sourceType + ":" + formNo + ":" + version;
  }

  private String resolveOaNo(QuoteNormalizedHeader header, QuoteIngestRequest request) {
    String oaNo = header == null ? null : header.getOaNo();
    if (StringUtils.hasText(oaNo)) {
      return oaNo.trim();
    }
    if (request != null && StringUtils.hasText(request.getExternalFormNo())) {
      return request.getExternalFormNo().trim();
    }
    return "QI-" + UUID.randomUUID();
  }

  private boolean isCalculated(OaForm form) {
    return form != null && "已核算".equals(form.getCalcStatus());
  }

  private boolean differentAmount(BigDecimal left, BigDecimal right) {
    if (left == null || right == null) {
      return left != right;
    }
    return left.compareTo(right) != 0;
  }

  private String toJson(Object value) {
    try {
      return objectMapper.writeValueAsString(value);
    } catch (JsonProcessingException ex) {
      throw new QuoteIngestException("接入报文 JSON 序列化失败");
    }
  }

  private String sha256(String text) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException ex) {
      throw new QuoteIngestException("当前 JDK 不支持 SHA-256");
    }
  }

  private Integer booleanToTinyint(Boolean value) {
    return value == null ? null : (value ? 1 : 0);
  }

  private String itemKey(String externalLineId, Integer seq) {
    return StringUtils.hasText(externalLineId) ? "E:" + externalLineId.trim() : "S:" + seq;
  }

  private String defaultCode(String value, String defaultValue) {
    return StringUtils.hasText(value) ? value.trim() : defaultValue;
  }

  private String coalesce(String first, String second) {
    return StringUtils.hasText(first) ? first.trim() : second;
  }
}
