package com.sanhua.marketingcost.service.ingest;

import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.IncompleteQuoteRepricing;
import com.sanhua.marketingcost.service.IncompleteQuoteRepricing.PreviousClose;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.sanhua.marketingcost.dto.ingest.QuoteBomStatusItemResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteCostingWorkspaceResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteIngestLogDetailResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteIngestLogListItemResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteRequestConfirmClassificationRequest;
import com.sanhua.marketingcost.dto.ingest.QuoteRequestDetailResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteRequestExtraFeeResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteRequestExtraFieldResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteRequestIngestSummaryResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteRequestItemResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteRequestListItemResponse;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.service.costing.OemProductDefaults;
import com.sanhua.marketingcost.entity.OaFormExtraFee;
import com.sanhua.marketingcost.entity.OaFormHeaderExtraField;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.OaFormItemExtraField;
import com.sanhua.marketingcost.entity.QuoteBomPreparationRecord;
import com.sanhua.marketingcost.entity.QuoteBomStatus;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.entity.QuoteIngestLog;
import com.sanhua.marketingcost.enums.QuoteBomStatusCode;
import com.sanhua.marketingcost.enums.QuoteClassificationStatus;
import com.sanhua.marketingcost.enums.QuoteCostRunStatus;
import com.sanhua.marketingcost.enums.QuoteIngestStatus;
import com.sanhua.marketingcost.mapper.OaFormExtraFeeMapper;
import com.sanhua.marketingcost.mapper.OaFormHeaderExtraFieldMapper;
import com.sanhua.marketingcost.mapper.OaFormItemExtraFieldMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.service.costing.OaCostingDivision;
import com.sanhua.marketingcost.mapper.QuoteBomPreparationRecordMapper;
import com.sanhua.marketingcost.mapper.DrawingVerificationTaskMapper;
import com.sanhua.marketingcost.mapper.QuoteBomStatusMapper;
import com.sanhua.marketingcost.mapper.QuoteCostRunVersionMapper;
import com.sanhua.marketingcost.mapper.QuoteIngestLogMapper;
import com.sanhua.marketingcost.service.QuoteCostingWorkspaceService;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class QuoteRequestQueryServiceImpl implements QuoteRequestQueryService {
  private final QuotePricingPeriod pricingPeriods;
  private final IncompleteQuoteRepricing repricing;
  @org.springframework.beans.factory.annotation.Autowired
  private QuoteItemOemStore quoteItemOem;

  private com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy oaWorkflowAccess;

  @org.springframework.beans.factory.annotation.Autowired
  public void setOaWorkflowAccess(
      com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy policy) {
    this.oaWorkflowAccess = policy;
  }

  private static final int DEFAULT_PAGE_NO = 1;
  private static final int DEFAULT_PAGE_SIZE = 20;
  private static final int MAX_PAGE_SIZE = 200;
  private static final int SUMMARY_LIMIT = 500;
  private static final String PACKAGING_TYPE_UNKNOWN = "UNKNOWN";
  private static final String PACKAGING_TYPE_BARE = "NAKED_PRODUCT";
  private static final String PACKAGING_TYPE_NON_BARE = "PACKAGED_PRODUCT";

  private final OemProductDefaults oemDefaults;
  private final OaFormMapper oaFormMapper;
  private final OaFormItemMapper oaFormItemMapper;
  private final OaFormExtraFeeMapper oaFormExtraFeeMapper;
  private final OaFormHeaderExtraFieldMapper oaFormHeaderExtraFieldMapper;
  private final OaFormItemExtraFieldMapper oaFormItemExtraFieldMapper;
  private final QuoteBomStatusMapper quoteBomStatusMapper;
  private final QuoteBomPreparationRecordMapper quoteBomPreparationRecordMapper;
  private final DrawingVerificationTaskMapper drawingVerificationTaskMapper;
  private final QuoteCostRunVersionMapper quoteCostRunVersionMapper;
  private final QuoteIngestLogMapper quoteIngestLogMapper;
  private final QuoteCostingWorkspaceService quoteCostingWorkspaceService;

  public QuoteRequestQueryServiceImpl(
      OemProductDefaults oemDefaults,
      OaFormMapper oaFormMapper,
      OaFormItemMapper oaFormItemMapper,
      OaFormExtraFeeMapper oaFormExtraFeeMapper,
      OaFormHeaderExtraFieldMapper oaFormHeaderExtraFieldMapper,
      OaFormItemExtraFieldMapper oaFormItemExtraFieldMapper,
      QuoteBomStatusMapper quoteBomStatusMapper,
      QuoteBomPreparationRecordMapper quoteBomPreparationRecordMapper,
      DrawingVerificationTaskMapper drawingVerificationTaskMapper,
      QuoteCostRunVersionMapper quoteCostRunVersionMapper,
      QuoteIngestLogMapper quoteIngestLogMapper,
      QuoteCostingWorkspaceService quoteCostingWorkspaceService,
      QuotePricingPeriod pricingPeriods, IncompleteQuoteRepricing repricing) {
    this.repricing = repricing;
    this.pricingPeriods = pricingPeriods;
    this.oemDefaults = oemDefaults;
    this.oaFormMapper = oaFormMapper;
    this.oaFormItemMapper = oaFormItemMapper;
    this.oaFormExtraFeeMapper = oaFormExtraFeeMapper;
    this.oaFormHeaderExtraFieldMapper = oaFormHeaderExtraFieldMapper;
    this.oaFormItemExtraFieldMapper = oaFormItemExtraFieldMapper;
    this.quoteBomStatusMapper = quoteBomStatusMapper;
    this.quoteBomPreparationRecordMapper = quoteBomPreparationRecordMapper;
    this.drawingVerificationTaskMapper = drawingVerificationTaskMapper;
    this.quoteCostRunVersionMapper = quoteCostRunVersionMapper;
    this.quoteIngestLogMapper = quoteIngestLogMapper;
    this.quoteCostingWorkspaceService = quoteCostingWorkspaceService;
  }

  @Override
  public PageResult<QuoteRequestListItemResponse> pageRequests(
      Integer pageNo,
      Integer pageSize,
      String oaNo,
      String processCode,
      String sourceType,
      String classificationStatus,
      String customer,
      String quoteScenario,
      String completionStatus) {
    LambdaQueryWrapper<OaForm> query =
        Wrappers.lambdaQuery(OaForm.class)
            .like(StringUtils.hasText(oaNo), OaForm::getOaNo, trimToNull(oaNo))
            .like(StringUtils.hasText(processCode), OaForm::getProcessCode, trimToNull(processCode))
            .eq(StringUtils.hasText(sourceType), OaForm::getSourceType, trimToNull(sourceType))
            .like(StringUtils.hasText(customer), OaForm::getCustomer, trimToNull(customer))
            .eq(StringUtils.hasText(quoteScenario), OaForm::getQuoteScenario, trimToNull(quoteScenario))
            .eq(
                StringUtils.hasText(classificationStatus),
                OaForm::getClassificationStatus,
                trimToNull(classificationStatus))
            .orderByDesc(OaForm::getApplyDate)
            .orderByDesc(OaForm::getId);
    query.apply(QuoteVisibilityContext.formCondition("oa_form"));
    String unit = BusinessUnitContext.getCurrentBusinessUnitType();
    boolean filter = StringUtils.hasText(completionStatus);
    Map<Long, PreviousClose> previous = filter ? applyCompletionFilter(query, completionStatus.trim(), unit) : Map.of();
    Page<OaForm> page = new Page<>(normalizePageNo(pageNo), normalizePageSize(pageSize));
    Page<OaForm> result = oaFormMapper.selectPage(page, query);
    List<QuoteRequestListItemResponse> rows = new ArrayList<>();
    if (!filter) previous = repricing.forOrders(result.getRecords().stream().map(OaForm::getId).toList(), unit, null);
    for (OaForm form : result.getRecords()) {
      rows.add(toListItem(form, previous.get(form.getId())));
    }
    return new PageResult<>(rows, result.getTotal());
  }

  /** Match the same visible, active product lines and status precedence used by aggregateCalcStatus. */
  private Map<Long, PreviousClose> applyCompletionFilter(LambdaQueryWrapper<OaForm> query, String completion, String unit) {
    if (!"DONE".equals(completion) && !"NOT_DONE".equals(completion)) {
      throw new IllegalArgumentException("核算状态应为 DONE 或 NOT_DONE");
    }
    // 分页前只核对筛选范围内有结账明细的单，避免上月四款与本月一款拼成“已核算”。
    Map<Long, PreviousClose> previous = Map.of();
    if (repricing.enabledFor(unit)) {
      var candidates = query.clone().select(OaForm::getId)
          .exists("SELECT 1 FROM lp_quote_month_close_item ci WHERE ci.oa_no=oa_form.oa_no");
      var ids = oaFormMapper.selectList(candidates).stream().map(OaForm::getId).toList();
      previous = repricing.forOrders(ids, unit, null);
    }
    var incomplete = previous.entrySet().stream().filter(e -> e.getValue().needsCosting()).map(Map.Entry::getKey).toList();
    String scope = " FROM oa_form_item qi WHERE qi.oa_form_id=oa_form.id AND qi.deleted=0";
    if (StringUtils.hasText(unit)) scope += " AND qi.business_unit_type={0}";
    String state = "TRIM(COALESCE(qi.calc_status,''))";
    String pending = "(" + state + " IN ('CALCULATING','RUNNING','试算中','待核算') OR "
        + "(qi.calc_at IS NULL AND qi.confirmed_cost_version_id IS NULL AND "
        + state + " NOT IN ('CALCULATED','DONE','SUCCESS','已核算')))";
    String done = "(EXISTS (SELECT 1" + scope + ") AND NOT EXISTS (SELECT 1" + scope + " AND " + pending + "))";
    String condition = "DONE".equals(completion) ? done : "NOT " + done;
    query.and(group -> {
      if (StringUtils.hasText(unit)) group.apply(condition, unit);
      else group.apply(condition);
      if (incomplete.isEmpty()) return;
      if ("DONE".equals(completion)) group.notIn(OaForm::getId, incomplete);
      else group.or().in(OaForm::getId, incomplete);
    });
    return previous;
  }

  @Override
  public QuoteRequestDetailResponse getRequestDetail(String oaNo) {
    OaForm form = requireForm(oaNo);
    return buildDetail(form);
  }

  @Override
  @Transactional
  public QuoteRequestDetailResponse confirmClassification(
      String oaNo, QuoteRequestConfirmClassificationRequest request) {
    OaForm form = requireForm(oaNo);
    String quoteScenario = trimToNull(request == null ? null : request.getQuoteScenario());
    if (quoteScenario == null) {
      quoteScenario = trimToNull(form.getQuoteScenario());
    }
    if (quoteScenario == null) {
      throw new QuoteIngestException("报价场景不能为空，无法确认分类");
    }
    String businessUnitType = trimToNull(request == null ? null : request.getBusinessUnitType());
    if (businessUnitType == null) {
      businessUnitType = trimToNull(form.getBusinessUnitType());
    }

    form.setQuoteScenario(quoteScenario);
    form.setClassificationStatus(QuoteClassificationStatus.CONFIRMED.getCode());
    if (businessUnitType != null) {
      form.setBusinessUnitType(businessUnitType);
    }
    form.setUpdatedAt(LocalDateTime.now());
    oaFormMapper.updateById(form);

    oaFormItemMapper.update(
        null,
        new UpdateWrapper<OaFormItem>()
            .eq("oa_form_id", form.getId())
            .set("classification_status", QuoteClassificationStatus.CONFIRMED.getCode())
            .set(businessUnitType != null, "business_unit_type", businessUnitType)
            .set("updated_at", LocalDateTime.now()));

    QuoteIngestLog log = findIngestLog(form);
    if (log != null) {
      log.setQuoteScenario(quoteScenario);
      log.setClassificationStatus(QuoteClassificationStatus.CONFIRMED.getCode());
      if (QuoteIngestStatus.CLASSIFY_PENDING.getCode().equals(log.getIngestStatus())) {
        log.setIngestStatus(QuoteIngestStatus.IMPORTED.getCode());
      }
      log.setUpdatedAt(LocalDateTime.now());
      quoteIngestLogMapper.updateById(log);
    }
    return buildDetail(form);
  }

  @Override
  public PageResult<QuoteIngestLogListItemResponse> pageLogs(
      Integer pageNo, Integer pageSize, String oaNo, String sourceType, String ingestStatus) {
    LambdaQueryWrapper<QuoteIngestLog> query =
        Wrappers.lambdaQuery(QuoteIngestLog.class)
            .like(StringUtils.hasText(oaNo), QuoteIngestLog::getOaNo, trimToNull(oaNo))
            .eq(
                StringUtils.hasText(sourceType),
                QuoteIngestLog::getSourceType,
                trimToNull(sourceType))
            .eq(
                StringUtils.hasText(ingestStatus),
                QuoteIngestLog::getIngestStatus,
                trimToNull(ingestStatus))
            .orderByDesc(QuoteIngestLog::getReceivedAt)
            .orderByDesc(QuoteIngestLog::getId);
    if (QuoteVisibilityContext.restricted()) {
      query.apply(QuoteVisibilityContext.ingestLogCondition("lp_quote_ingest_log"));
    }
    Page<QuoteIngestLog> page =
        quoteIngestLogMapper.selectPage(
            new Page<>(normalizePageNo(pageNo), normalizePageSize(pageSize)), query);
    List<QuoteIngestLogListItemResponse> rows = new ArrayList<>();
    for (QuoteIngestLog log : page.getRecords()) {
      rows.add(toLogListItem(log));
    }
    return new PageResult<>(rows, page.getTotal());
  }

  @Override
  public QuoteIngestLogDetailResponse getLogDetail(Long id) {
    if (id == null) {
      throw new QuoteIngestException("接入流水 ID 不能为空");
    }
    QuoteIngestLog log = quoteIngestLogMapper.selectById(id);
    if (log == null) {
      throw new QuoteIngestException("接入流水不存在: " + id);
    }
    return toLogDetail(log);
  }

  private QuoteRequestListItemResponse toListItem(OaForm form, PreviousClose previous) {
    List<OaFormItem> items = listItems(form.getId());
    List<QuoteBomStatus> statuses = listBomStatus(form.getOaNo());
    String bomAggregateStatus = aggregateBomStatus(items.size(), statuses);
    QuoteIngestLog log = findIngestLog(form);
    QuoteRequestListItemResponse row = new QuoteRequestListItemResponse();
    row.setId(form.getId());
    row.setOaNo(form.getOaNo());
    row.setProcessCode(form.getProcessCode());
    row.setProcessName(form.getProcessName());
    row.setSourceType(form.getSourceType());
    row.setSourceSystem(form.getSourceSystem());
    row.setQuoteScenario(form.getQuoteScenario());
    row.setCustomer(form.getCustomer());
    row.setSalespersonName(form.getApplicantName());
    row.setApplyDate(form.getApplyDate());
    row.setApplicantUnit(form.getApplicantUnit());
    row.setApplicantDept(form.getApplicantDept());
    row.setApplicantOffice(form.getApplicantOffice());
    row.setProductCount(items.size());
    row.setIngestStatus(log == null ? null : log.getIngestStatus());
    row.setClassificationStatus(form.getClassificationStatus());
    row.setBomAggregateStatus(bomAggregateStatus);
    row.setRepricing(previous);
    row.setCalcStatus(aggregateCalcStatus(items, previous));
    row.setCalculable(isCalculable(form, items.size(), bomAggregateStatus));
    row.setIngestAt(log == null ? form.getCreatedAt() : log.getReceivedAt());
    return row;
  }

  private QuoteRequestDetailResponse buildDetail(OaForm form) {
    String activeMonth = pricingPeriods.currentMonth(form.getBusinessUnitType());
    List<OaFormItem> items = listItems(form.getId());
    var productDefaults = oemDefaults.forItems(form, items);
    Map<Long, QuoteItemOem> oemItems = quoteItemOem == null ? Map.of() : quoteItemOem.forForm(form.getId());
    List<QuoteBomStatus> statuses = listBomStatus(form.getOaNo());
    Map<Long, QuoteBomStatus> statusByItemId = toStatusMap(statuses);
    Map<Long, QuoteCostRunVersion> latestCostRunByItemId =
        latestCostRunByItemId(form.getOaNo(), items);
    Map<Long, QuoteCostingWorkspace> workspaceByItemId =
        workspaceByItemId(items, activeMonth);
    Map<Long, QuoteBomPreparationRecord> preparationByItemId = preparationByItemId(items);
    String bomAggregateStatus = aggregateBomStatus(items.size(), statuses);

    QuoteRequestDetailResponse response = toDetailHeader(form);
    response.setOaWorkflow(oaWorkflowAccess.view(form.getId()));
    response.setCalcStatus(aggregateCalcStatus(items, repricing.forOrder(form.getId(), form.getBusinessUnitType(), activeMonth)));
    response.setBomAggregateStatus(bomAggregateStatus);
    response.setCalculable(isCalculable(form, items.size(), bomAggregateStatus));
    for (OaFormItem item : items) {
      var row = toItemResponse(item, statusByItemId.get(item.getId()), latestCostRunByItemId.get(item.getId()),
          workspaceByItemId.get(item.getId()), preparationByItemId.get(item.getId()), activeMonth);
      var oem = oemItems.getOrDefault(item.getId(), QuoteItemOem.ORDINARY);
      row.setOem(oem.enabled());
      QuoteCostingWorkspaceResponse.projectResolvedProfile(workspaceByItemId.get(item.getId()),
          row.getCostingWorkspace(), oem.enabled());
      row.setOemCompressor(quoteItemOem != null && quoteItemOem.directPurchase(form, item, oem));
      row.setOemAuxiliaryRequired(oem.auxiliaryRequired());
      row.setOemToolingOverhaulIncluded(oem.toolingOverhaulIncluded());
      row.setOemProductReusable(OemProductDefaults.Product.from(form, item).reusable());
      var productDefault = productDefaults.get(item.getId());
      if (productDefault != null) row.setOemProductRevision(productDefault.revision());
      if (row.isOemCompressor()) {
        QuoteCostingWorkspaceResponse.projectCompressor(row.getBomStatus(), row.getCostingWorkspace());
        row.setElectronicDrawingAccountingMonth(null);
      }
      response.getItems().add(row);
    }
    // 待人工确认时尚未生成 BOM 准备记录；从当前取图任务补上真实月份，产品行才能展示修正入口。
    var drawingTasks = drawingVerificationTaskMapper.findActiveForQuote(
        form.getOaNo(), activeMonth, form.getBusinessUnitType());
    if (drawingTasks != null) {
      var byItem = new java.util.HashMap<Long, String>();
      drawingTasks.forEach(task -> byItem.putIfAbsent(task.getOaFormItemId(), task.getAccountingMonth()));
      response.getItems().forEach(row -> {
        if (!row.isOemCompressor() && byItem.containsKey(row.getId())) row.setElectronicDrawingAccountingMonth(byItem.get(row.getId()));
      });
    }
    for (OaFormExtraFee fee : listExtraFees(form.getId())) {
      response.getExtraFees().add(toExtraFee(fee));
    }
    for (OaFormHeaderExtraField field : listHeaderExtraFields(form.getId())) {
      response.getExtraFields().add(toExtraField(field));
    }
    for (OaFormItemExtraField field : listItemExtraFields(form.getId())) {
      response.getExtraFields().add(toExtraField(field));
    }
    response.setIngestLog(toIngestSummary(findIngestLog(form)));
    return response;
  }

  private QuoteRequestDetailResponse toDetailHeader(OaForm form) {
    QuoteRequestDetailResponse response = new QuoteRequestDetailResponse();
    response.setId(form.getId());
    response.setOaNo(form.getOaNo());
    response.setSourceType(form.getSourceType());
    response.setSourceSystem(form.getSourceSystem());
    response.setExternalFormNo(form.getExternalFormNo());
    response.setProcessCode(form.getProcessCode());
    response.setProcessName(form.getProcessName());
    response.setQuoteScenario(form.getQuoteScenario());
    response.setExpenseProductCategory(form.getExpenseProductCategory());
    response.setFormType(form.getFormType());
    response.setApplyDate(form.getApplyDate());
    response.setCustomer(form.getCustomer());
    response.setSourceCompany(form.getSourceCompany());
    response.setSourceBusinessDivision(OaCostingDivision.resolve(form, oaFormMapper));
    response.setApplicantDept(form.getApplicantDept());
    response.setApplicantOffice(form.getApplicantOffice());
    response.setApplicantName(form.getApplicantName());
    response.setApplicantUnit(form.getApplicantUnit());
    response.setUrgency(form.getUrgency());
    response.setProductAttr(form.getProductAttr());
    response.setPriceLinkMode(form.getPriceLinkMode());
    response.setOverseasSalesMode(form.getOverseasSalesMode());
    response.setTradeTerms(form.getTradeTerms());
    response.setExchangeRate(form.getExchangeRate());
    response.setCopperPrice(form.getCopperPrice());
    response.setZincPrice(form.getZincPrice());
    response.setAluminumPrice(form.getAluminumPrice());
    response.setSteelPrice(form.getSteelPrice());
    response.setSilverPrice(form.getSilverPrice());
    response.setGoldPrice(form.getGoldPrice());
    response.setSus304Price(form.getSus304Price());
    response.setSus316lPrice(form.getSus316lPrice());
    response.setBoardTender(form.getBoardTender());
    response.setOtherMaterial(form.getOtherMaterial());
    response.setBaseShipping(form.getBaseShipping());
    response.setCalcStatus(form.getCalcStatus());
    response.setCalcAt(form.getCalcAt());
    response.setClassificationStatus(form.getClassificationStatus());
    response.setSaleLink(form.getSaleLink());
    response.setRemark(form.getRemark());
    response.setBusinessUnitType(form.getBusinessUnitType());
    response.setAccountingPeriodMonth(form.getAccountingPeriodMonth());
    response.setCreatedAt(form.getCreatedAt());
    response.setUpdatedAt(form.getUpdatedAt());
    return response;
  }

  private QuoteRequestItemResponse toItemResponse(
      OaFormItem item,
      QuoteBomStatus status,
      QuoteCostRunVersion latestCostRun,
      QuoteCostingWorkspace workspace,
      QuoteBomPreparationRecord preparation, String activeMonth) {
    QuoteRequestItemResponse response = new QuoteRequestItemResponse();
    response.setId(item.getId());
    response.setSeq(item.getSeq());
    response.setExternalLineId(item.getExternalLineId());
    response.setProductName(item.getProductName());
    response.setMaterialNo(item.getMaterialNo());
    response.setSunlModel(item.getSunlModel());
    response.setCustomerCode(item.getCustomerCode());
    response.setCustomerDrawing(item.getCustomerDrawing());
    response.setSpec(item.getSpec());
    response.setProductAttr(item.getProductAttr());
    response.setBusinessType(item.getBusinessType());
    response.setFirstQuoteFlag(item.getFirstQuoteFlag());
    response.setCertificationRequired(item.getCertificationRequired());
    response.setOriginCountry(item.getOriginCountry());
    response.setPackageType(item.getPackageType());
    response.setPackageMethod(item.getPackageMethod());
    response.setPackageComponentCode(item.getPackageComponentCode());
    response.setPackageQty(item.getPackageQty());
    response.setShippingFee(item.getShippingFee());
    response.setSupportQty(item.getSupportQty());
    response.setAnnualVolume(item.getAnnualVolume());
    response.setProjectNo(item.getProjectNo());
    response.setProductStatus(item.getProductStatus());
    response.setScrapRate(item.getScrapRate());
    response.setUnitLaborCost(item.getUnitLaborCost());
    response.setTechnicianName(item.getTechnicianName());
    response.setQuoterName(latestCostRun == null ? null : latestCostRun.getConfirmedBy());
    response.setClassificationStatus(item.getClassificationStatus());
    response.setTotalWithShip(item.getTotalWithShip());
    response.setTotalNoShip(item.getTotalNoShip());
    response.setMaterialCost(item.getMaterialCost());
    response.setLaborCost(item.getLaborCost());
    response.setManufacturingCost(item.getManufacturingCost());
    response.setManagementCost(item.getManagementCost());
    response.setValidMonth(item.getValidMonth());
    response.setSus304WeightG(item.getSus304WeightG());
    response.setSus316WeightG(item.getSus316WeightG());
    response.setCopperWeightG(item.getCopperWeightG());
    response.setBusinessUnitType(item.getBusinessUnitType());
    response.setValidDate(item.getValidDate());
    response.setCalcStatus(resolveItemCalcStatus(item, latestCostRun, workspace));
    response.setCalcAt(item.getCalcAt());
    response.setConfirmedCostVersionId(item.getConfirmedCostVersionId());
    if (preparation != null && StringUtils.hasText(preparation.getElectronicWorkflowStage())) {
      response.setElectronicDrawingWorkflowId(item.getId());
      response.setElectronicDrawingAccountingMonth(preparation.getCostPeriodMonth());
      response.setElectronicDrawingStage(preparation.getElectronicWorkflowStage());
    }
    response.setBomStatus(toBomStatusResponse(item, status));
    response.setCostingWorkspace(toWorkspaceResponse(item, latestCostRun, workspace, activeMonth));
    return response;
  }

  private Map<Long, QuoteBomPreparationRecord> preparationByItemId(List<OaFormItem> items) {
    List<Long> itemIds =
        items == null
            ? List.of()
            : items.stream().map(OaFormItem::getId).filter(id -> id != null).distinct().toList();
    if (itemIds.isEmpty()) return Map.of();
    List<QuoteBomPreparationRecord> rows =
        quoteBomPreparationRecordMapper.selectList(
            new QueryWrapper<QuoteBomPreparationRecord>()
                .in("oa_form_item_id", itemIds)
                .eq("active_flag", 1)
                .orderByDesc("id"));
    Map<Long, QuoteBomPreparationRecord> result = new LinkedHashMap<>();
    for (QuoteBomPreparationRecord row :
        rows == null ? List.<QuoteBomPreparationRecord>of() : rows) {
      if (row != null && row.getOaFormItemId() != null) {
        result.putIfAbsent(row.getOaFormItemId(), row);
      }
    }
    return result;
  }

  private Map<Long, QuoteCostingWorkspace> workspaceByItemId(
      List<OaFormItem> items, String periodMonth) {
    List<Long> itemIds =
        items == null
            ? List.of()
            : items.stream().map(OaFormItem::getId).filter(id -> id != null).distinct().toList();
    if (itemIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, QuoteCostingWorkspace> result = new LinkedHashMap<>();
    for (QuoteCostingWorkspace workspace :
        quoteCostingWorkspaceService.findAll(itemIds, periodMonth)) {
      if (workspace != null && workspace.getOaFormItemId() != null) {
        result.put(workspace.getOaFormItemId(), workspace);
      }
    }
    return result;
  }

  private Map<Long, QuoteCostRunVersion> latestCostRunByItemId(
      String oaNo, List<OaFormItem> items) {
    List<Long> itemIds =
        items == null
            ? List.of()
            : items.stream().map(OaFormItem::getId).filter(id -> id != null).distinct().toList();
    if (itemIds.isEmpty()) {
      return Map.of();
    }
    List<QuoteCostRunVersion> versions =
        quoteCostRunVersionMapper.selectList(
            Wrappers.lambdaQuery(QuoteCostRunVersion.class)
                .isNull(QuoteCostRunVersion::getRepriceNo)
                .eq(QuoteCostRunVersion::getOaNo, oaNo)
                .in(QuoteCostRunVersion::getOaFormItemId, itemIds)
                .in(
                    QuoteCostRunVersion::getStatus,
                    List.of("RUNNING", "TRIAL", "SUCCESS", "CONFIRMED"))
                .orderByDesc(QuoteCostRunVersion::getId));
    Map<Long, QuoteCostRunVersion> result = new LinkedHashMap<>();
    if (versions == null) {
      return result;
    }
    for (QuoteCostRunVersion version : versions) {
      if (version != null && version.getOaFormItemId() != null) {
        result.putIfAbsent(version.getOaFormItemId(), version);
      }
    }
    return result;
  }

  private String resolveItemCalcStatus(
      OaFormItem item, QuoteCostRunVersion latestCostRun, QuoteCostingWorkspace workspace) {
    if (workspace != null
        && ("QUEUED".equals(workspace.getWorkspaceStatus())
            || "RUNNING".equals(workspace.getWorkspaceStatus()))) {
      return "试算中";
    }
    String itemStatus = normalizeCalcStatus(item.getCalcStatus(), false);
    if ("待核算".equals(itemStatus)) return "待核算";
    if ("试算中".equals(itemStatus)
        || (latestCostRun != null && QuoteCostRunStatus.isInProgress(latestCostRun.getStatus()))) {
      return "试算中";
    }
    boolean hasConfirmedCost =
        item.getCalcAt() != null
            || item.getConfirmedCostVersionId() != null
            || (latestCostRun != null
                && QuoteCostRunStatus.isCurrentSuccess(latestCostRun.getStatus()));
    if (hasConfirmedCost) {
      return "已核算";
    }
    return "未核算";
  }

  private QuoteBomStatusItemResponse toBomStatusResponse(OaFormItem item, QuoteBomStatus status) {
    QuoteBomStatusItemResponse response = new QuoteBomStatusItemResponse();
    response.setSeq(item.getSeq());
    response.setOaFormItemId(item.getId());
    response.setProductCode(QuoteProductIdentityUtils.resolveCostingCode(item));
    response.setProductModel(item.getSunlModel());
    if (status == null) {
      response.setProductPackagingType(PACKAGING_TYPE_UNKNOWN);
      response.setBomStatus(
          StringUtils.hasText(item.getMaterialNo())
              ? QuoteBomStatusCode.NOT_CHECKED.getCode()
              : QuoteBomStatusCode.NO_BOM.getCode());
      response.setErrorMessage(
          StringUtils.hasText(item.getMaterialNo()) ? null : "新品暂无正式料号，请先由技术补齐完整BOM");
      return response;
    }
    response.setId(status.getId());
    response.setProductCode(status.getProductCode());
    response.setProductModel(status.getProductModel());
    response.setProductPackagingType(toStoredPackagingType(status.getProductType()));
    response.setBomStatus(status.getBomStatus());
    response.setBomSource(status.getBomSource());
    response.setBomPurpose(status.getBomPurpose());
    response.setBomVersion(status.getBomVersion());
    response.setEffectiveFrom(status.getEffectiveFrom());
    response.setEffectiveTo(status.getEffectiveTo());
    response.setCheckedAt(status.getCheckedAt());
    response.setSyncBatchId(status.getSyncBatchId());
    response.setErrorMessage(status.getErrorMessage());
    return response;
  }

  private QuoteCostingWorkspaceResponse toWorkspaceResponse(
      OaFormItem item, QuoteCostRunVersion latestCostRun, QuoteCostingWorkspace workspace,
      String currentPeriodMonth) {
    Long historicalVersionId =
        item.getConfirmedCostVersionId() != null
            ? item.getConfirmedCostVersionId()
            : latestCostRun != null
                    && QuoteCostRunStatus.isCurrentSuccess(latestCostRun.getStatus())
                ? latestCostRun.getId()
                : null;
    if (workspace == null && historicalVersionId == null) {
      return null;
    }
    String historicalPeriodMonth = historicalPeriodMonth(latestCostRun);
    boolean historicalPeriodChanged =
        workspace == null
            && historicalVersionId != null
            && !currentPeriodMonth.equals(historicalPeriodMonth);
    QuoteCostingWorkspaceResponse response = new QuoteCostingWorkspaceResponse();
    response.setProductCode(
        workspace == null
            ? QuoteProductIdentityUtils.resolveCostingCode(item)
            : workspace.getProductCode());
    response.setPeriodMonth(workspace == null ? currentPeriodMonth : workspace.getPeriodMonth());
    if (workspace == null) {
      response.setWorkspaceStatus(historicalPeriodChanged ? "STALE" : "SUCCESS");
      response.setCurrentStep(historicalPeriodChanged ? "PRODUCT_DETAIL" : "COST_RUN");
      response.setInputChanged(historicalPeriodChanged);
      response.setAttentionCode(historicalPeriodChanged ? "PERIOD_CHANGED" : null);
      response.setStaleReasonCode(historicalPeriodChanged ? "PERIOD_CHANGED" : null);
      response.setGapCount(0);
      response.setCarriedForwardPriceCount(0);
      response.setCurrentCostVersionId(historicalVersionId);
      return response;
    }

    boolean inputChanged =
        !com.sanhua.marketingcost.service.QuoteCostingStateProjection.hasCurrentAttemptState(workspace.getWorkspaceStatus())
            && StringUtils.hasText(workspace.getInputFingerprint())
            && StringUtils.hasText(workspace.getLastSuccessInputFingerprint())
            && !workspace.getInputFingerprint().equals(workspace.getLastSuccessInputFingerprint());
    response.setWorkspaceStatus(inputChanged ? "STALE" : workspace.getWorkspaceStatus());
    response.setCurrentStep(workspace.getCurrentStep());
    response.setInputChanged(inputChanged);
    response.setAttentionCode(inputChanged ? "INPUT_CHANGED" : null);
    response.setGapCount(workspace.getGapCount());
    response.setCarriedForwardPriceCount(workspace.getCarriedForwardPriceCount());
    response.setStaleReasonCode(workspace.getStaleReasonCode());
    response.setLastErrorStep(workspace.getLastErrorStep());
    response.setLastErrorCode(workspace.getLastErrorCode());
    response.setLastErrorMessage(workspace.getLastErrorMessage());
    response.setCurrentBomBuildBatchId(workspace.getCurrentBomBuildBatchId());
    response.setCurrentPrepareNo(workspace.getCurrentPrepareNo());
    response.setCurrentCostVersionId(
        workspace.getCurrentCostVersionId() == null
            ? historicalVersionId
            : workspace.getCurrentCostVersionId());
    response.setLastTaskId(workspace.getLastTaskId());
    response.setLockVersion(workspace.getLockVersion());
    response.setLastCheckedAt(workspace.getLastCheckedAt());
    return response;
  }

  private String historicalPeriodMonth(QuoteCostRunVersion latestCostRun) {
    return latestCostRun != null && StringUtils.hasText(latestCostRun.getPricingMonth())
        ? latestCostRun.getPricingMonth()
        : null;
  }

  private String toStoredPackagingType(String productType) {
    if ("BARE".equalsIgnoreCase(productType)) {
      return PACKAGING_TYPE_BARE;
    }
    if ("NON_BARE".equalsIgnoreCase(productType)) {
      return PACKAGING_TYPE_NON_BARE;
    }
    return PACKAGING_TYPE_UNKNOWN;
  }

  private QuoteRequestExtraFeeResponse toExtraFee(OaFormExtraFee fee) {
    QuoteRequestExtraFeeResponse response = new QuoteRequestExtraFeeResponse();
    response.setId(fee.getId());
    response.setOaFormItemId(fee.getOaFormItemId());
    response.setFeeScope(fee.getFeeScope());
    response.setBusinessUnitType(fee.getBusinessUnitType());
    response.setFeeCode(fee.getFeeCode());
    response.setFeeName(fee.getFeeName());
    response.setFeeCategory(fee.getFeeCategory());
    response.setAmount(fee.getAmount());
    response.setUnit(fee.getUnit());
    response.setTaxIncluded(fee.getTaxIncluded());
    response.setAllocationMethod(fee.getAllocationMethod());
    response.setAllocatedAmount(fee.getAllocatedAmount());
    response.setBearer(fee.getBearer());
    response.setProjectNo(fee.getProjectNo());
    response.setSourceType(fee.getSourceType());
    response.setSourceFieldName(fee.getSourceFieldName());
    response.setSourceFieldPath(fee.getSourceFieldPath());
    response.setRemark(fee.getRemark());
    return response;
  }

  private QuoteRequestExtraFieldResponse toExtraField(OaFormHeaderExtraField field) {
    QuoteRequestExtraFieldResponse response = new QuoteRequestExtraFieldResponse();
    response.setId(field.getId());
    response.setFieldCode(field.getFieldCode());
    response.setFieldName(field.getFieldName());
    response.setFieldValue(field.getFieldValue());
    response.setFieldValueNumber(field.getFieldValueNumber());
    response.setFieldValueDate(field.getFieldValueDate());
    response.setValueType(field.getValueType());
    response.setSourceFieldName(field.getSourceFieldName());
    response.setSourceFieldPath(field.getSourceFieldPath());
    return response;
  }

  private QuoteRequestExtraFieldResponse toExtraField(OaFormItemExtraField field) {
    QuoteRequestExtraFieldResponse response = new QuoteRequestExtraFieldResponse();
    response.setId(field.getId());
    response.setOaFormItemId(field.getOaFormItemId());
    response.setFieldCode(field.getFieldCode());
    response.setFieldName(field.getFieldName());
    response.setFieldValue(field.getFieldValue());
    response.setFieldValueNumber(field.getFieldValueNumber());
    response.setFieldValueDate(field.getFieldValueDate());
    response.setValueType(field.getValueType());
    response.setSourceFieldName(field.getSourceFieldName());
    response.setSourceFieldPath(field.getSourceFieldPath());
    return response;
  }

  private QuoteRequestIngestSummaryResponse toIngestSummary(QuoteIngestLog log) {
    if (log == null) {
      return null;
    }
    QuoteRequestIngestSummaryResponse response = new QuoteRequestIngestSummaryResponse();
    response.setId(log.getId());
    response.setRequestId(log.getRequestId());
    response.setIdempotencyKey(log.getIdempotencyKey());
    response.setSourceType(log.getSourceType());
    response.setSourceSystem(log.getSourceSystem());
    response.setExternalFormNo(log.getExternalFormNo());
    response.setIngestStatus(log.getIngestStatus());
    response.setClassificationStatus(log.getClassificationStatus());
    response.setPayloadSummary(abbreviate(log.getPayloadJson()));
    response.setNormalizedSummary(abbreviate(log.getNormalizedJson()));
    response.setValidationErrors(log.getValidationErrors());
    response.setWarningMessages(log.getWarningMessages());
    response.setErrorMessage(log.getErrorMessage());
    response.setReceivedAt(log.getReceivedAt());
    response.setProcessedAt(log.getProcessedAt());
    return response;
  }

  private QuoteIngestLogListItemResponse toLogListItem(QuoteIngestLog log) {
    QuoteIngestLogListItemResponse response = new QuoteIngestLogListItemResponse();
    response.setId(log.getId());
    response.setRequestId(log.getRequestId());
    response.setIdempotencyKey(log.getIdempotencyKey());
    response.setSourceType(log.getSourceType());
    response.setSourceSystem(log.getSourceSystem());
    response.setExternalFormNo(log.getExternalFormNo());
    response.setOaNo(log.getOaNo());
    response.setProcessCode(log.getProcessCode());
    response.setProcessName(log.getProcessName());
    response.setQuoteScenario(log.getQuoteScenario());
    response.setIngestStatus(log.getIngestStatus());
    response.setClassificationStatus(log.getClassificationStatus());
    response.setErrorMessage(log.getErrorMessage());
    response.setReceivedAt(log.getReceivedAt());
    response.setProcessedAt(log.getProcessedAt());
    return response;
  }

  private QuoteIngestLogDetailResponse toLogDetail(QuoteIngestLog log) {
    QuoteIngestLogDetailResponse response = new QuoteIngestLogDetailResponse();
    response.setId(log.getId());
    response.setRequestId(log.getRequestId());
    response.setIdempotencyKey(log.getIdempotencyKey());
    response.setPayloadHash(log.getPayloadHash());
    response.setSourceType(log.getSourceType());
    response.setSourceSystem(log.getSourceSystem());
    response.setExternalFormNo(log.getExternalFormNo());
    response.setOaNo(log.getOaNo());
    response.setProcessCode(log.getProcessCode());
    response.setProcessName(log.getProcessName());
    response.setQuoteScenario(log.getQuoteScenario());
    response.setIngestStatus(log.getIngestStatus());
    response.setClassificationStatus(log.getClassificationStatus());
    response.setPayloadJson(log.getPayloadJson());
    response.setNormalizedJson(log.getNormalizedJson());
    response.setValidationErrors(log.getValidationErrors());
    response.setWarningMessages(log.getWarningMessages());
    response.setErrorMessage(log.getErrorMessage());
    response.setReceivedAt(log.getReceivedAt());
    response.setProcessedAt(log.getProcessedAt());
    response.setCreatedBy(log.getCreatedBy());
    response.setCreatedAt(log.getCreatedAt());
    response.setUpdatedAt(log.getUpdatedAt());
    return response;
  }

  private OaForm requireForm(String oaNo) {
    String normalized = trimToNull(oaNo);
    if (normalized == null) {
      throw new QuoteIngestException("报价单号不能为空");
    }
    OaForm form =
        oaFormMapper.selectOne(Wrappers.lambdaQuery(OaForm.class).eq(OaForm::getOaNo, normalized));
    if (form == null) {
      throw new QuoteIngestException("报价单不存在: " + normalized);
    }
    return form;
  }

  private List<OaFormItem> listItems(Long oaFormId) {
    return oaFormItemMapper.selectList(
        Wrappers.lambdaQuery(OaFormItem.class)
            .eq(OaFormItem::getOaFormId, oaFormId)
            .orderByAsc(OaFormItem::getSeq)
            .orderByAsc(OaFormItem::getId));
  }

  private List<OaFormExtraFee> listExtraFees(Long oaFormId) {
    return oaFormExtraFeeMapper.selectList(
        Wrappers.lambdaQuery(OaFormExtraFee.class)
            .eq(OaFormExtraFee::getOaFormId, oaFormId)
            .orderByAsc(OaFormExtraFee::getOaFormItemId)
            .orderByAsc(OaFormExtraFee::getId));
  }

  private List<OaFormHeaderExtraField> listHeaderExtraFields(Long oaFormId) {
    return oaFormHeaderExtraFieldMapper.selectList(
        Wrappers.lambdaQuery(OaFormHeaderExtraField.class)
            .eq(OaFormHeaderExtraField::getOaFormId, oaFormId)
            .orderByAsc(OaFormHeaderExtraField::getId));
  }

  private List<OaFormItemExtraField> listItemExtraFields(Long oaFormId) {
    return oaFormItemExtraFieldMapper.selectList(
        Wrappers.lambdaQuery(OaFormItemExtraField.class)
            .eq(OaFormItemExtraField::getOaFormId, oaFormId)
            .orderByAsc(OaFormItemExtraField::getOaFormItemId)
            .orderByAsc(OaFormItemExtraField::getId));
  }

  private List<QuoteBomStatus> listBomStatus(String oaNo) {
    return quoteBomStatusMapper.selectList(
        Wrappers.lambdaQuery(QuoteBomStatus.class).eq(QuoteBomStatus::getOaNo, oaNo));
  }

  private QuoteIngestLog findIngestLog(OaForm form) {
    if (form == null) {
      return null;
    }
    if (form.getIngestLogId() != null) {
      return quoteIngestLogMapper.selectById(form.getIngestLogId());
    }
    List<QuoteIngestLog> logs =
        quoteIngestLogMapper.selectList(
            Wrappers.lambdaQuery(QuoteIngestLog.class)
                .eq(QuoteIngestLog::getOaNo, form.getOaNo())
                .orderByDesc(QuoteIngestLog::getId));
    return logs.isEmpty() ? null : logs.get(0);
  }

  private Map<Long, QuoteBomStatus> toStatusMap(List<QuoteBomStatus> statuses) {
    Map<Long, QuoteBomStatus> map = new LinkedHashMap<>();
    for (QuoteBomStatus status : statuses) {
      map.put(status.getOaFormItemId(), status);
    }
    return map;
  }

  private String aggregateBomStatus(int itemCount, List<QuoteBomStatus> statuses) {
    if (itemCount <= 0 || statuses.isEmpty()) {
      return QuoteBomStatusCode.NOT_CHECKED.getCode();
    }
    if (hasStatus(statuses, QuoteBomStatusCode.CHECK_FAILED.getCode())) {
      return QuoteBomStatusCode.CHECK_FAILED.getCode();
    }
    if (hasStatus(statuses, QuoteBomStatusCode.SYNCING.getCode())) {
      return QuoteBomStatusCode.SYNCING.getCode();
    }
    if (hasStatus(statuses, QuoteBomStatusCode.ENTRY_IN_PROGRESS.getCode())) {
      return QuoteBomStatusCode.ENTRY_IN_PROGRESS.getCode();
    }
    if (hasStatus(statuses, QuoteBomStatusCode.ENTRY_PENDING.getCode())) {
      return QuoteBomStatusCode.ENTRY_PENDING.getCode();
    }
    if (hasStatus(statuses, QuoteBomStatusCode.NO_BOM.getCode())) {
      return QuoteBomStatusCode.NO_BOM.getCode();
    }
    if (hasStatus(statuses, QuoteBomStatusCode.EXPIRED.getCode())) {
      return QuoteBomStatusCode.EXPIRED.getCode();
    }
    if (statuses.size() < itemCount) {
      return QuoteBomStatusCode.NOT_CHECKED.getCode();
    }
    if (allStatus(statuses, QuoteBomStatusCode.SYNCED.getCode())) {
      return QuoteBomStatusCode.SYNCED.getCode();
    }
    if (allStatus(statuses, QuoteBomStatusCode.REUSED_CURRENT_MONTH.getCode())) {
      return QuoteBomStatusCode.REUSED_CURRENT_MONTH.getCode();
    }
    if (allStatus(statuses, QuoteBomStatusCode.CURRENT_MONTH_QUOTED.getCode())) {
      return QuoteBomStatusCode.CURRENT_MONTH_QUOTED.getCode();
    }
    if (allStatus(statuses, QuoteBomStatusCode.U9_BOM_EXISTS.getCode())) {
      return QuoteBomStatusCode.U9_BOM_EXISTS.getCode();
    }
    if (allStatus(statuses, QuoteBomStatusCode.MANUAL_ENTERED.getCode())) {
      return QuoteBomStatusCode.MANUAL_ENTERED.getCode();
    }
    if (allCostReadyStatus(statuses)) {
      return QuoteBomStatusCode.SYNCED.getCode();
    }
    return QuoteBomStatusCode.NOT_CHECKED.getCode();
  }

  private boolean isCalculable(OaForm form, int itemCount, String bomAggregateStatus) {
    return itemCount > 0
        && QuoteClassificationStatus.CONFIRMED.getCode().equals(form.getClassificationStatus())
        && isCostReadyBomStatus(bomAggregateStatus);
  }

  private String aggregateCalcStatus(List<OaFormItem> items, PreviousClose previous) {
    if (previous != null && previous.needsCosting()) return "待核算";
    if (items == null || items.isEmpty()) {
      return "未核算";
    }
    if (items.stream().anyMatch(item -> item != null && "待核算".equals(item.getCalcStatus()))) {
      return "待核算";
    }
    for (OaFormItem item : items) {
      if (item == null
          || !"已核算"
              .equals(
                  normalizeCalcStatus(
                      item.getCalcStatus(),
                      item.getCalcAt() != null || item.getConfirmedCostVersionId() != null))) {
        return "未核算";
      }
    }
    return "已核算";
  }

  private String normalizeCalcStatus(String calcStatus, boolean hasConfirmedCost) {
    String text = calcStatus == null ? "" : calcStatus.trim();
    if ("待核算".equals(text)) return "待核算";
    if ("CALCULATING".equals(text) || "RUNNING".equals(text) || "试算中".equals(text)) {
      return "试算中";
    }
    if (hasConfirmedCost
        || "CALCULATED".equals(text)
        || "DONE".equals(text)
        || "SUCCESS".equals(text)
        || "已核算".equals(text)) {
      return "已核算";
    }
    return "未核算";
  }

  private boolean hasStatus(List<QuoteBomStatus> statuses, String code) {
    for (QuoteBomStatus status : statuses) {
      if (code.equals(status.getBomStatus())) {
        return true;
      }
    }
    return false;
  }

  private boolean allStatus(List<QuoteBomStatus> statuses, String code) {
    for (QuoteBomStatus status : statuses) {
      if (!code.equals(status.getBomStatus())) {
        return false;
      }
    }
    return true;
  }

  private boolean allCostReadyStatus(List<QuoteBomStatus> statuses) {
    for (QuoteBomStatus status : statuses) {
      if (!isCostReadyBomStatus(status.getBomStatus())) {
        return false;
      }
    }
    return true;
  }

  private boolean isCostReadyBomStatus(String bomStatus) {
    // 成本试算只认已经确认有可用 BOM 的状态；历史补录中、过期、无 BOM 等状态必须继续阻断。
    return QuoteBomStatusCode.SYNCED.getCode().equals(bomStatus)
        || QuoteBomStatusCode.REUSED_CURRENT_MONTH.getCode().equals(bomStatus)
        || QuoteBomStatusCode.CURRENT_MONTH_QUOTED.getCode().equals(bomStatus)
        || QuoteBomStatusCode.U9_BOM_EXISTS.getCode().equals(bomStatus)
        || QuoteBomStatusCode.MANUAL_ENTERED.getCode().equals(bomStatus);
  }

  private long normalizePageNo(Integer pageNo) {
    if (pageNo == null || pageNo < 1) {
      return DEFAULT_PAGE_NO;
    }
    return pageNo.longValue();
  }

  private long normalizePageSize(Integer pageSize) {
    if (pageSize == null || pageSize < 1) {
      return DEFAULT_PAGE_SIZE;
    }
    return Math.min(pageSize, MAX_PAGE_SIZE);
  }

  private String trimToNull(String value) {
    if (!StringUtils.hasText(value)) {
      return null;
    }
    return value.trim();
  }

  private String abbreviate(String value) {
    if (value == null || value.length() <= SUMMARY_LIMIT) {
      return value;
    }
    return value.substring(0, SUMMARY_LIMIT);
  }
}
