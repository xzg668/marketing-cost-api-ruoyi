package com.sanhua.marketingcost.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.sanhua.marketingcost.dto.CmsEffectiveSourceGenerateResponse;
import com.sanhua.marketingcost.dto.CmsEffectiveSourceRefreshRequest;
import com.sanhua.marketingcost.dto.PlanEligibility;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.entity.CmsCostSourceEffectiveLog;
import com.sanhua.marketingcost.entity.CmsPlanCostRaw;
import com.sanhua.marketingcost.entity.CmsProductSubjectCostRaw;
import com.sanhua.marketingcost.entity.CmsSubjectSettingRaw;
import com.sanhua.marketingcost.entity.CmsWorkshopLaborRaw;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveLogMapper;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.CmsProductSubjectCostRawMapper;
import com.sanhua.marketingcost.mapper.CmsSubjectSettingRawMapper;
import com.sanhua.marketingcost.mapper.CmsWorkshopLaborRawMapper;
import com.sanhua.marketingcost.service.CmsPlanEligibilityService;
import com.sanhua.marketingcost.service.CmsSalaryCostSourceEffectiveService;
import com.sanhua.marketingcost.service.costing.CmsSourcePeriod;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class CmsSalaryCostSourceEffectiveServiceImpl implements CmsSalaryCostSourceEffectiveService {
  public static final String SALARY_DIRECT = "SALARY_DIRECT";
  public static final String SALARY_INDIRECT = "SALARY_INDIRECT";
  private static final String DIRECT_LABOR_SUBJECT_CODE = "0301";
  private static final String DIRECT_LABOR_SUBJECT_NAME = "直接人工工资";
  private static final String FIRST_SUBJECT_SALARY = "工资";
  private static final String INDIRECT_LABOR_SUBJECT_NAME = "辅助人员工资";
  private static final String PLAN_TABLE = "cms_plan_cost_raw";
  private static final String WORKSHOP_TABLE = "cms_workshop_labor_raw";
  private static final String SUBJECT_TABLE = "cms_product_subject_cost_raw";
  private static final BigDecimal CENT_TO_YUAN = new BigDecimal("100");

  private final CmsWorkshopLaborRawMapper workshopLaborRawMapper;
  private final CmsProductSubjectCostRawMapper productSubjectCostRawMapper;
  private final CmsSubjectSettingRawMapper subjectSettingRawMapper;
  private final CmsCostSourceEffectiveMapper effectiveMapper;
  private final CmsCostSourceEffectiveLogMapper logMapper;
  private final CmsPlanEligibilityService planEligibilityService;

  public CmsSalaryCostSourceEffectiveServiceImpl(
      CmsWorkshopLaborRawMapper workshopLaborRawMapper,
      CmsProductSubjectCostRawMapper productSubjectCostRawMapper,
      CmsSubjectSettingRawMapper subjectSettingRawMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      CmsCostSourceEffectiveLogMapper logMapper,
      CmsPlanEligibilityService planEligibilityService) {
    this.workshopLaborRawMapper = workshopLaborRawMapper;
    this.productSubjectCostRawMapper = productSubjectCostRawMapper;
    this.subjectSettingRawMapper = subjectSettingRawMapper;
    this.effectiveMapper = effectiveMapper;
    this.logMapper = logMapper;
    this.planEligibilityService = planEligibilityService;
  }

  @Override
  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"SALARY"},wholeUnit=true)
  public CmsEffectiveSourceGenerateResponse generateDefaultSources(
      int costYear, String operator, String businessUnitType) {
    CmsEffectiveSourceGenerateResponse response = new CmsEffectiveSourceGenerateResponse();
    response.setCostYear(costYear);
    applySalarySources(response, costYear, operator, businessUnitType, true, null);
    return response;
  }

  @Override
  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"SALARY"},wholeUnit=true)
  public CmsEffectiveSourceGenerateResponse synchronizeDefaultSources(
      int costYear, String operator, String businessUnitType) {
    CmsEffectiveSourceGenerateResponse response = new CmsEffectiveSourceGenerateResponse();
    response.setCostYear(costYear);
    CmsDefaultSourceSync sync = new CmsDefaultSourceSync(
        effectiveMapper, logMapper, costYear, normalizeBusinessUnit(businessUnitType),
        List.of(SALARY_DIRECT, SALARY_INDIRECT), operator);
    applySalarySources(response, costYear, operator, businessUnitType, true, sync);
    sync.removeMissingDefaults(response);
    return response;
  }

  @Override
  @Transactional
  public CmsEffectiveSourceGenerateResponse ensureDefaultSources(
      int costYear, String operator, String businessUnitType) {
    CmsEffectiveSourceGenerateResponse response = new CmsEffectiveSourceGenerateResponse();
    response.setCostYear(costYear);
    applySalarySources(response, costYear, operator, businessUnitType, false, null);
    return response;
  }

  private void applySalarySources(CmsEffectiveSourceGenerateResponse response, int year, String operator,
      String unit, boolean updateExistingDefault, CmsDefaultSourceSync sync) {
    var direct = aggregateDirect(year, unit);
    var indirect = aggregateIndirect(year, unit);
    var withLaborDetail = new HashSet<String>();
    direct.values().forEach(row -> withLaborDetail.add(row.parentCode));
    indirect.values().forEach(row -> withLaborDetail.add(row.parentCode));
    // 两类工资明细都缺失时，首个已审批计划月的明确零值可作为工资来源。
    for (var plan : planEligibilityService.confirmedZeroSalaryPlans(CmsSourcePeriod.months(year), unit, null)) {
      if (!withLaborDetail.contains(plan.getParentCode())) {
        var aggregate = zeroPlan(plan);
        direct.put(key(aggregate.parentCode, aggregate.period), aggregate);
      }
    }
    var corrections = new LinkedHashMap<String, CmsCostSourceEffectiveMapper.CorrectedPeriod>();
    for (var correction : effectiveMapper.correctedPeriods(year, normalizeBusinessUnit(unit))) {
      corrections.put(correction.productCode(), correction);
      String floor = correction.adoptedPeriod() != null ? correction.adoptedPeriod() : correction.originalPeriod();
      if (floor == null) continue;
      // 对被纠正的料号，后续月份也可以有单月审批明确的计划零工资。
      for (var period : CmsSourcePeriod.months(year)) {
        String key = key(correction.productCode(), period);
        if (period.compareTo(floor) < 0 || direct.containsKey(key) || indirect.containsKey(key)) continue;
        var zero = planEligibilityService.confirmedZeroSalaryPlans(List.of(period), unit, correction.productCode());
        if (!zero.isEmpty()) direct.put(key, zeroPlan(zero.getFirst()));
      }
    }
    applyAggregates(response, year, SALARY_DIRECT, direct, operator, unit, updateExistingDefault, sync, corrections);
    applyAggregates(response, year, SALARY_INDIRECT, indirect, operator, unit, updateExistingDefault, sync, Map.of());
  }

  private Aggregate zeroPlan(CmsPlanCostRaw plan) {
    var result = new Aggregate(plan.getParentCode(), plan.getEffectivePeriod());
    result.planZero = true;
    result.rowIds.add(plan.getId());
    return result;
  }

  @Override
  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"SALARY"},wholeUnit=true)
  public CmsCostSourceEffective refreshSource(
      CmsEffectiveSourceRefreshRequest request, String operator, String businessUnitType) {
    validateRefreshRequest(request);
    if (!SALARY_DIRECT.equals(request.getSourceType()) && !SALARY_INDIRECT.equals(request.getSourceType())) {
      throw new IllegalArgumentException("工资来源类型只支持 SALARY_DIRECT / SALARY_INDIRECT");
    }
    Aggregate aggregate =
        SALARY_DIRECT.equals(request.getSourceType())
            ? directAggregate(request.getParentCode(), request.getNewPeriod(), businessUnitType)
            : indirectAggregate(request.getParentCode(), request.getNewPeriod(), businessUnitType);
    if (aggregate == null) {
      throw new IllegalArgumentException("未找到该料号在新期间的 CMS 工资来源");
    }
    PlanEligibility eligibility = eligibility(request.getParentCode(), request.getNewPeriod(), businessUnitType);
    boolean allowed =
        SALARY_DIRECT.equals(request.getSourceType())
            ? eligibility.isDirectLaborAllowed()
            : eligibility.isIndirectLaborAllowed();
    if (!allowed) {
      insertLog(null, request.getCostYear(), request.getSourceType(), aggregate, null, "BLOCKED", eligibility.getReason(), operator, businessUnitType);
      throw new IllegalArgumentException(eligibility.getReason());
    }
    CmsCostSourceEffective existing =
        findExisting(request.getCostYear(), request.getSourceType(), request.getParentCode(), businessUnitType);
    CmsCostSourceEffective oldSnapshot = copyEffective(existing);
    CmsCostSourceEffective saved =
        upsert(existing, request.getCostYear(), request.getSourceType(), aggregate, 0, request.getRefreshReason(), operator, businessUnitType);
    insertLog(saved.getId(), request.getCostYear(), request.getSourceType(), aggregate, oldSnapshot, "REFRESH", request.getRefreshReason(), operator, businessUnitType);
    return saved;
  }

  @Override
  @Transactional(readOnly = true)
  public CmsCostSourceEffective previewDirectSource(String parentCode, String period, String businessUnitType) {
    PlanEligibility eligibility = eligibility(parentCode, period, businessUnitType);
    if (!eligibility.isDirectLaborAllowed()) {
      throw new IllegalArgumentException(eligibility.getReason());
    }
    Aggregate aggregate = directAggregate(parentCode, period, businessUnitType);
    if (aggregate == null) {
      throw new IllegalArgumentException("未找到该料号在" + period + "的 CMS 车间料工费");
    }
    return previewSource(aggregate, SALARY_DIRECT, businessUnitType);
  }

  @Override
  @Transactional(readOnly = true)
  public CmsCostSourceEffective previewIndirectSource(String parentCode, String period, String businessUnitType) {
    PlanEligibility eligibility = eligibility(parentCode, period, businessUnitType);
    if (!eligibility.isIndirectLaborAllowed()) {
      throw new IllegalArgumentException(eligibility.getReason());
    }
    Aggregate aggregate = indirectAggregate(parentCode, period, businessUnitType);
    if (aggregate == null) {
      throw new IllegalArgumentException("未找到该料号在" + period + "的 CMS 辅助人员工资");
    }
    return previewSource(aggregate, SALARY_INDIRECT, businessUnitType);
  }

  private CmsCostSourceEffective previewSource(Aggregate aggregate, String type, String businessUnitType) {
    CmsCostSourceEffective source = new CmsCostSourceEffective();
    source.setParentCode(aggregate.parentCode);
    source.setPeriod(aggregate.period);
    source.setSourceType(type);
    source.setSubjectCode(subjectCode(type, aggregate));
    source.setSubjectName(subjectName(type, aggregate));
    source.setBusinessUnitType(normalizeBusinessUnit(businessUnitType));
    source.setSourceTable(sourceTable(type, aggregate));
    source.setSourceRowIds(joinIds(aggregate.rowIds));
    source.setAmountYuan(aggregate.amount.setScale(6, RoundingMode.HALF_UP));
    return source;
  }

  private Aggregate directAggregate(String parentCode, String period, String businessUnitType) {
    List<CmsWorkshopLaborRaw> rows = workshopLaborRawMapper.selectList(new QueryWrapper<CmsWorkshopLaborRaw>()
        .select("id", "working_cost_cent")
        .eq("parent_code", parentCode)
        .eq("period", period)
        .eq("business_unit_type", normalizeBusinessUnit(businessUnitType))
        .orderByAsc("id"));
    if (rows.isEmpty()) {
      var plans = planEligibilityService.confirmedZeroSalaryPlans(List.of(period), businessUnitType, parentCode);
      return plans.isEmpty() || indirectAggregate(parentCode, period, businessUnitType) != null
          ? null : zeroPlan(plans.getFirst());
    }
    var aggregate = new Aggregate(parentCode, period);
    for (var row : rows) addDirectRow(aggregate, row);
    return aggregate;
  }

  @Override
  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"SALARY"},wholeUnit=true)
  public CmsEffectiveSourceGenerateResponse refreshParentPeriod(
      CmsEffectiveSourceRefreshRequest request, String operator, String businessUnitType) {
    validateParentPeriodRefreshRequest(request);
    CmsEffectiveSourceGenerateResponse response = new CmsEffectiveSourceGenerateResponse();
    response.setCostYear(request.getCostYear());
    refreshSalaryType(
        response,
        request,
        SALARY_DIRECT,
        directAggregate(request.getParentCode(), request.getNewPeriod(), businessUnitType),
        operator,
        businessUnitType);
    refreshSalaryType(
        response,
        request,
        SALARY_INDIRECT,
        indirectAggregate(request.getParentCode(), request.getNewPeriod(), businessUnitType),
        operator,
        businessUnitType);
    return response;
  }

  private void refreshSalaryType(
      CmsEffectiveSourceGenerateResponse response,
      CmsEffectiveSourceRefreshRequest request,
      String sourceType,
      Aggregate aggregate,
      String operator,
      String businessUnitType) {
    if (aggregate == null) {
      response.setSkippedCount(response.getSkippedCount() + 1);
      return;
    }
    PlanEligibility eligibility = eligibility(request.getParentCode(), request.getNewPeriod(), businessUnitType);
    boolean allowed =
        SALARY_DIRECT.equals(sourceType)
            ? eligibility.isDirectLaborAllowed()
            : eligibility.isIndirectLaborAllowed();
    if (!allowed) {
      response.setBlockedCount(response.getBlockedCount() + 1);
      insertLog(null, request.getCostYear(), sourceType, aggregate, null, "BLOCKED", eligibility.getReason(), operator, businessUnitType);
      return;
    }
    CmsCostSourceEffective existing =
        findExisting(request.getCostYear(), sourceType, request.getParentCode(), businessUnitType);
    CmsCostSourceEffective oldSnapshot = copyEffective(existing);
    CmsCostSourceEffective saved =
        upsert(existing, request.getCostYear(), sourceType, aggregate, 0, request.getRefreshReason(), operator, businessUnitType);
    if (existing == null) {
      response.setInsertedCount(response.getInsertedCount() + 1);
    } else {
      response.setUpdatedCount(response.getUpdatedCount() + 1);
    }
    insertLog(saved.getId(), request.getCostYear(), sourceType, aggregate, oldSnapshot, "REFRESH", request.getRefreshReason(), operator, businessUnitType);
  }

  private void applyAggregates(
      CmsEffectiveSourceGenerateResponse response,
      int costYear,
      String sourceType,
      Map<String, Aggregate> aggregates,
      String operator,
      String businessUnitType,
      boolean updateExistingDefault,
      CmsDefaultSourceSync sync, Map<String, CmsCostSourceEffectiveMapper.CorrectedPeriod> corrections) {
    Map<String, List<Aggregate>> byParent = new LinkedHashMap<>();
    for (Aggregate aggregate : aggregates.values()) {
      byParent.computeIfAbsent(aggregate.parentCode, ignored -> new ArrayList<>()).add(aggregate);
    }
    Map<String, PlanEligibility> eligibilityByKey = eligibilityMap(aggregates.values(), businessUnitType);
    for (Map.Entry<String, List<Aggregate>> entry : byParent.entrySet()) {
      List<Aggregate> candidates = entry.getValue();
      candidates.sort(Comparator.comparing(aggregate -> aggregate.period));
      var correction = corrections.get(entry.getKey());
      if (correction != null) {
        if (!Long.valueOf(correction.correctionId()).equals(
            effectiveMapper.lockCurrentCorrection(costYear, normalizeBusinessUnit(businessUnitType), entry.getKey()))) {
          throw new java.util.ConcurrentModificationException("同步期间财务工资修正已更新，请重试");
        }
        String floor = correction.adoptedPeriod() != null ? correction.adoptedPeriod() : correction.originalPeriod();
        if (floor != null) candidates.removeIf(candidate -> candidate.period.compareTo(floor) < 0
            || !candidate.planZero && !candidate.hasDirectAmount);
        if (correction.adoptedPeriod() == null && floor != null) {
          // 稳定排序保留月份升序。优先尝试与原错价不同的工资，再核对各自月份的工时审批。
          candidates.sort(Comparator.comparing(candidate -> candidate.amount.compareTo(correction.originalAmount()) == 0));
        }
      }
      Aggregate selected = null;
      PlanEligibility selectedEligibility = null;
      for (Aggregate candidate : candidates) {
        PlanEligibility eligibility =
            eligibilityByKey.getOrDefault(
                key(candidate.parentCode, candidate.period),
                PlanEligibility.missingPlan(candidate.parentCode, candidate.period));
        boolean allowed = SALARY_DIRECT.equals(sourceType) ? eligibility.isDirectLaborAllowed() : eligibility.isIndirectLaborAllowed();
        if (allowed) {
          selected = candidate;
          selectedEligibility = eligibility;
          break;
        }
        response.setBlockedCount(response.getBlockedCount() + 1);
        // 自动同步在批次汇总中记录阻断数量，避免每次扫描都追加相同的阻断明细。
        if (sync == null) {
          insertLog(null, costYear, sourceType, candidate, null, "BLOCKED", eligibility.getReason(), operator, businessUnitType);
        }
      }
      if (selected == null) {
        continue;
      }
      CmsCostSourceEffective existing =
          findExisting(costYear, sourceType, selected.parentCode, businessUnitType);
      boolean adopting = correction != null && correction.originalPeriod() != null
          && correction.adoptedPeriod() == null && selected.amount.compareTo(correction.originalAmount()) != 0;
      if (!adopting && existing != null
          && (Integer.valueOf(0).equals(existing.getDefaultFlag()) || !updateExistingDefault)) {
        response.setSkippedCount(response.getSkippedCount() + 1);
        continue;
      }
      CmsCostSourceEffective oldSnapshot = copyEffective(existing);
      String reason = adopting ? "财务临时修正后采用已审批的 CMS 工资" : selectedEligibility.getReason();
      CmsCostSourceEffective saved =
          upsert(existing, costYear, sourceType, selected, 1, reason, operator, businessUnitType);
      if (saved == null) {
        if (correction != null) throw new java.util.ConcurrentModificationException("同步期间工资采用期间已更新，请重试");
        response.setSkippedCount(response.getSkippedCount() + 1);
        continue;
      }
      if (adopting) {
        effectiveMapper.adoptCorrectedPeriod(correction.correctionId(), correction.originalPeriod(), selected.period);
      }
      if (sync != null) {
        sync.recordSelection(oldSnapshot, saved, response);
      } else {
        if (existing == null) {
          response.setInsertedCount(response.getInsertedCount() + 1);
        } else {
          response.setUpdatedCount(response.getUpdatedCount() + 1);
        }
        insertLog(saved.getId(), costYear, sourceType, selected, oldSnapshot, "DEFAULT", reason, operator, businessUnitType);
      }
    }
  }

  private Map<String, PlanEligibility> eligibilityMap(
      Collection<Aggregate> aggregates, String businessUnitType) {
    LinkedHashSet<String> parentCodes = new LinkedHashSet<>();
    LinkedHashSet<String> periods = new LinkedHashSet<>();
    for (Aggregate aggregate : aggregates) {
      if (StringUtils.hasText(aggregate.parentCode) && StringUtils.hasText(aggregate.period)) {
        parentCodes.add(aggregate.parentCode);
        periods.add(aggregate.period);
      }
    }
    if (parentCodes.isEmpty() || periods.isEmpty()) {
      return new LinkedHashMap<>();
    }
    return planEligibilityService.checkEligibility(parentCodes, periods, normalizeBusinessUnit(businessUnitType));
  }

  private Map<String, Aggregate> aggregateDirect(int costYear, String businessUnitType) {
    Map<String, Aggregate> result = new LinkedHashMap<>();
    // Process each row as it arrives; retaining millions of raw entities exhausts the API heap.
    workshopLaborRawMapper.forEachDirectLaborSource(
        CmsSourcePeriod.months(costYear), businessUnitType, context -> {
        CmsWorkshopLaborRaw row = context.getResultObject();
        if (!StringUtils.hasText(row.getParentCode()) || !StringUtils.hasText(row.getPeriod())) {
          return;
        }
        Aggregate aggregate =
            result.computeIfAbsent(key(row.getParentCode(), row.getPeriod()),
                ignored -> new Aggregate(row.getParentCode(), row.getPeriod()));
        addDirectRow(aggregate, row);
      });
    return result;
  }

  private void addDirectRow(Aggregate aggregate, CmsWorkshopLaborRaw row) {
    if (row.getWorkingCostCent() != null) aggregate.hasDirectAmount = true;
    aggregate.amount = aggregate.amount.add(toYuan(row.getWorkingCostCent()));
    aggregate.rowIds.add(row.getId());
    aggregate.fillSubject(DIRECT_LABOR_SUBJECT_CODE, DIRECT_LABOR_SUBJECT_NAME);
    aggregate.fillMeta(row.getParentName(), row.getParentSpec(), row.getParentType(), row.getFirstUnitName());
  }

  private Map<String, Aggregate> aggregateIndirect(int costYear, String businessUnitType) {
    SubjectDefinition indirectSubject = loadIndirectLaborSubject(businessUnitType);
    if (indirectSubject == null) {
      return new LinkedHashMap<>();
    }
    List<CmsProductSubjectCostRaw> rows =
        productSubjectCostRawMapper.selectList(
            new QueryWrapper<CmsProductSubjectCostRaw>()
                .in("period", CmsSourcePeriod.months(costYear))
                .eq("second_subject_code", indirectSubject.subjectCode)
                .eq(StringUtils.hasText(businessUnitType), "business_unit_type", businessUnitType));
    Map<String, Aggregate> result = new LinkedHashMap<>();
    for (CmsProductSubjectCostRaw row : rows) {
      String secondSubjectCode = trim(row.getSecondSubjectCode());
      if (!StringUtils.hasText(row.getParentCode())
          || !StringUtils.hasText(row.getPeriod())
          || !indirectSubject.subjectCode.equals(secondSubjectCode)) {
        continue;
      }
      Aggregate aggregate =
          result.computeIfAbsent(key(row.getParentCode(), row.getPeriod()), ignored -> new Aggregate(row.getParentCode(), row.getPeriod()));
      addIndirectRow(aggregate, row, indirectSubject);
    }
    return result;
  }

  private Aggregate indirectAggregate(String parentCode, String period, String businessUnitType) {
    SubjectDefinition subject = loadIndirectLaborSubject(businessUnitType);
    if (subject == null) return null;
    var rows = productSubjectCostRawMapper.selectList(new QueryWrapper<CmsProductSubjectCostRaw>()
        .eq("business_unit_type", normalizeBusinessUnit(businessUnitType))
        .eq("parent_code", parentCode).eq("period", period)
        .eq("second_subject_code", subject.subjectCode).orderByAsc("id"));
    if (rows.isEmpty()) return null;
    var aggregate = new Aggregate(parentCode, period);
    for (var row : rows) addIndirectRow(aggregate, row, subject);
    return aggregate;
  }

  private void addIndirectRow(Aggregate aggregate, CmsProductSubjectCostRaw row, SubjectDefinition subject) {
    aggregate.amount = aggregate.amount.add(toYuan(row.getMaterialPrice()));
    aggregate.rowIds.add(row.getId());
    aggregate.fillSubject(subject.subjectCode, subject.subjectName);
    aggregate.fillMeta(row.getParentName(), row.getParentSpec(), row.getParentType(), row.getFirstUnitName());
  }

  private SubjectDefinition loadIndirectLaborSubject(String businessUnitType) {
    List<CmsSubjectSettingRaw> settings =
        subjectSettingRawMapper.selectList(
            new QueryWrapper<CmsSubjectSettingRaw>()
                .eq("first_subject_name", FIRST_SUBJECT_SALARY)
                .eq("second_subject_name", INDIRECT_LABOR_SUBJECT_NAME)
                .eq(StringUtils.hasText(businessUnitType), "business_unit_type", businessUnitType)
                .orderByAsc("id"));
    for (CmsSubjectSettingRaw setting : settings) {
      String secondSubjectCode = trim(setting.getSecondSubjectCode());
      String secondSubjectName = trim(setting.getSecondSubjectName());
      if (StringUtils.hasText(secondSubjectCode) && StringUtils.hasText(secondSubjectName)) {
        return new SubjectDefinition(secondSubjectCode, secondSubjectName);
      }
    }
    return null;
  }

  private CmsCostSourceEffective upsert(
      CmsCostSourceEffective existing,
      int costYear,
      String sourceType,
      Aggregate aggregate,
      int defaultFlag,
      String reason,
      String operator,
      String businessUnitType) {
    CmsCostSourceEffective effective = existing == null ? new CmsCostSourceEffective() : existing;
    Integer previousFlag = effective.getDefaultFlag();
    String previousPeriod = effective.getPeriod();
    BigDecimal previousAmount = effective.getAmountYuan();
    effective.setCostYear(costYear);
    effective.setSourceType(sourceType);
    effective.setParentCode(aggregate.parentCode);
    effective.setPeriod(aggregate.period);
    effective.setSubjectCode(subjectCode(sourceType, aggregate));
    effective.setSubjectName(subjectName(sourceType, aggregate));
    effective.setSourceTable(sourceTable(sourceType, aggregate));
    effective.setSourceRowIds(joinIds(aggregate.rowIds));
    effective.setAmountYuan(aggregate.amount.setScale(6, RoundingMode.HALF_UP));
    effective.setDefaultFlag(defaultFlag);
    effective.setRefreshReason(reason);
    effective.setConfirmedBy(operator);
    effective.setBusinessUnitType(normalizeBusinessUnit(businessUnitType));
    if (existing == null) {
      effectiveMapper.insert(effective);
    } else if (defaultFlag == 1) {
      // A finance update can replace a default after the synchronization read it.
      int written = effectiveMapper.update(effective, new QueryWrapper<CmsCostSourceEffective>()
          .eq("id", effective.getId()).eq("default_flag", previousFlag)
          .eq("period", previousPeriod).eq("amount_yuan", previousAmount));
      if (written == 0) return null;
    } else {
      effectiveMapper.updateById(effective);
    }
    return effective;
  }

  private CmsCostSourceEffective findExisting(
      int costYear, String sourceType, String parentCode, String businessUnitType) {
    return effectiveMapper.selectOne(
        new QueryWrapper<CmsCostSourceEffective>()
            .eq("cost_year", costYear)
            .eq("source_type", sourceType)
            .eq("parent_code", parentCode)
            .eq("business_unit_type", normalizeBusinessUnit(businessUnitType))
            .last("LIMIT 1"));
  }

  private PlanEligibility eligibility(String parentCode, String period, String businessUnitType) {
    return planEligibilityService
        .checkEligibility(List.of(parentCode), List.of(period), normalizeBusinessUnit(businessUnitType))
        .getOrDefault(key(parentCode, period), PlanEligibility.missingPlan(parentCode, period));
  }

  private void insertLog(
      Long effectiveSourceId,
      int costYear,
      String sourceType,
      Aggregate aggregate,
      CmsCostSourceEffective existing,
      String actionType,
      String message,
      String operator,
      String businessUnitType) {
    CmsCostSourceEffectiveLog log = new CmsCostSourceEffectiveLog();
    log.setEffectiveSourceId(effectiveSourceId);
    log.setCostYear(costYear);
    log.setSourceType(sourceType);
    log.setParentCode(aggregate.parentCode);
    log.setOldPeriod(existing == null ? null : existing.getPeriod());
    log.setNewPeriod(aggregate.period);
    log.setSubjectCode(subjectCode(sourceType, aggregate));
    log.setSubjectName(subjectName(sourceType, aggregate));
    log.setOldAmountYuan(existing == null ? null : existing.getAmountYuan());
    log.setNewAmountYuan(aggregate.amount.setScale(6, RoundingMode.HALF_UP));
    log.setActionType(actionType);
    log.setMessage(message);
    log.setOperator(operator);
    log.setBusinessUnitType(normalizeBusinessUnit(businessUnitType));
    logMapper.insert(log);
  }

  private void validateRefreshRequest(CmsEffectiveSourceRefreshRequest request) {
    validateParentPeriodRefreshRequest(request);
    if (!StringUtils.hasText(request.getSourceType())) {
      throw new IllegalArgumentException("sourceType 不能为空");
    }
  }

  private void validateParentPeriodRefreshRequest(CmsEffectiveSourceRefreshRequest request) {
    if (request == null) {
      throw new IllegalArgumentException("刷新请求不能为空");
    }
    if (request.getCostYear() == null) {
      throw new IllegalArgumentException("costYear 不能为空");
    }
    if (!StringUtils.hasText(request.getParentCode())) {
      throw new IllegalArgumentException("parentCode 不能为空");
    }
    if (!StringUtils.hasText(request.getNewPeriod())) {
      throw new IllegalArgumentException("newPeriod 不能为空");
    }
    if (!CmsSourcePeriod.months(request.getCostYear()).contains(request.getNewPeriod())) {
      throw new IllegalArgumentException("新来源期间必须在上年 12 月至本年度 12 月之间");
    }
  }

  private BigDecimal toYuan(BigDecimal cent) {
    if (cent == null) {
      return BigDecimal.ZERO;
    }
    return cent.divide(CENT_TO_YUAN, 6, RoundingMode.HALF_UP);
  }

  private String key(String parentCode, String period) {
    return parentCode + "|" + period;
  }

  private String trim(String value) {
    return value == null ? null : value.trim();
  }

  private String joinIds(Collection<Long> ids) {
    return ids.stream().filter(id -> id != null).map(String::valueOf).collect(Collectors.joining(","));
  }

  private String sourceTable(String type, Aggregate aggregate) {
    if (aggregate.planZero) return PLAN_TABLE;
    return SALARY_DIRECT.equals(type) ? WORKSHOP_TABLE : SUBJECT_TABLE;
  }

  private String subjectCode(String sourceType, Aggregate aggregate) {
    if (SALARY_DIRECT.equals(sourceType)) {
      return DIRECT_LABOR_SUBJECT_CODE;
    }
    return aggregate == null || aggregate.subjectCode == null ? "" : aggregate.subjectCode;
  }

  private String subjectName(String sourceType, Aggregate aggregate) {
    if (SALARY_DIRECT.equals(sourceType)) {
      return DIRECT_LABOR_SUBJECT_NAME;
    }
    return aggregate == null ? null : aggregate.subjectName;
  }

  private String normalizeBusinessUnit(String businessUnitType) {
    return businessUnitType == null ? "" : businessUnitType;
  }

  private CmsCostSourceEffective copyEffective(CmsCostSourceEffective source) {
    if (source == null) {
      return null;
    }
    CmsCostSourceEffective copy = new CmsCostSourceEffective();
    copy.setId(source.getId());
    copy.setPeriod(source.getPeriod());
    copy.setAmountYuan(source.getAmountYuan());
    copy.setSubjectCode(source.getSubjectCode());
    copy.setSubjectName(source.getSubjectName());
    copy.setSourceTable(source.getSourceTable());
    return copy;
  }

  private static final class Aggregate {
    private final String parentCode;
    private final String period;
    private boolean planZero;
    private boolean hasDirectAmount;
    private final List<Long> rowIds = new ArrayList<>();
    private BigDecimal amount = BigDecimal.ZERO;
    private String productName;
    private String spec;
    private String model;
    private String businessUnit;
    private String subjectCode;
    private String subjectName;

    private Aggregate(String parentCode, String period) {
      this.parentCode = parentCode;
      this.period = period;
    }

    private void fillMeta(String productName, String spec, String model, String businessUnit) {
      if (!StringUtils.hasText(this.productName)) {
        this.productName = productName;
      }
      if (!StringUtils.hasText(this.spec)) {
        this.spec = spec;
      }
      if (!StringUtils.hasText(this.model)) {
        this.model = model;
      }
      if (!StringUtils.hasText(this.businessUnit)) {
        this.businessUnit = businessUnit;
      }
    }

    private void fillSubject(String subjectCode, String subjectName) {
      if (!StringUtils.hasText(this.subjectCode)) {
        this.subjectCode = subjectCode;
      }
      if (!StringUtils.hasText(this.subjectName)) {
        this.subjectName = subjectName;
      }
    }
  }

  private static final class SubjectDefinition {
    private final String subjectCode;
    private final String subjectName;

    private SubjectDefinition(String subjectCode, String subjectName) {
      this.subjectCode = subjectCode;
      this.subjectName = subjectName;
    }
  }
}
