package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.MaterialScrapRef;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 部品-废料映射 mapper —— V25 随 DerivedResolver 一并引入。 */
@Mapper
public interface MaterialScrapRefMapper extends BaseMapper<MaterialScrapRef> {
  @org.apache.ibatis.annotations.Select("SELECT * FROM vw_material_scrap_effective_current ${ew.customSqlSegment}")
  java.util.List<MaterialScrapRef> listCurrent(@Param("ew") com.baomidou.mybatisplus.core.conditions.Wrapper<MaterialScrapRef> filters);

  @Insert("""
      INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,business_unit_type,source_type)
      VALUES (DATE_FORMAT(UTC_TIMESTAMP()+INTERVAL 8 HOUR,'%Y-%m'),'FINANCE',#{material},#{scrap},#{unit},'MANUAL')
      ON DUPLICATE KEY UPDATE id=id
      """)
  void addManualMapping(@Param("material") String material, @Param("scrap") String scrap, @Param("unit") String unit);

  @org.apache.ibatis.annotations.SelectProvider(type=EffectiveScrapSql.class,method="page")
  com.baomidou.mybatisplus.extension.plugins.pagination.Page<MaterialScrapRef> effectivePage(
      com.baomidou.mybatisplus.extension.plugins.pagination.Page<MaterialScrapRef> page, @Param("month") String month,
      @Param("unit") String unit, @Param("ew") com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<MaterialScrapRef> filters);

  @Insert("""
      INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,business_unit_type,material_code,scrap_code,
          material_name,material_spec,material_unit,scrap_name,scrap_spec,scrap_unit,source_type,source_doc_no,
          cms_record_id,link_detail_id,cms_posting_period,cms_effective_date,approval_time,sync_time)
      VALUES (#{month},'FINANCE',#{r.businessUnitType},#{r.materialCode},#{r.scrapCode},
          #{r.materialName},#{r.materialSpec},#{r.materialUnit},#{r.scrapName},#{r.scrapSpec},#{r.scrapUnit},#{r.sourceType},
          #{r.sourceDocNo},#{r.cmsRecordId},#{r.linkDetailId},#{r.cmsPostingPeriod},#{r.cmsEffectiveDate},#{r.approvalTime},#{r.syncTime})
      ON DUPLICATE KEY UPDATE
          material_name=COALESCE(#{r.materialName},material_name),material_spec=COALESCE(#{r.materialSpec},material_spec),
          material_unit=COALESCE(#{r.materialUnit},material_unit),scrap_name=COALESCE(#{r.scrapName},scrap_name),
          scrap_spec=COALESCE(#{r.scrapSpec},scrap_spec),scrap_unit=COALESCE(#{r.scrapUnit},scrap_unit),
          source_doc_no=COALESCE(#{r.sourceDocNo},source_doc_no),cms_record_id=COALESCE(#{r.cmsRecordId},cms_record_id),
          link_detail_id=COALESCE(#{r.linkDetailId},link_detail_id),cms_posting_period=COALESCE(#{r.cmsPostingPeriod},cms_posting_period),
          cms_effective_date=COALESCE(#{r.cmsEffectiveDate},cms_effective_date),approval_time=COALESCE(#{r.approvalTime},approval_time),
          sync_time=COALESCE(#{r.syncTime},sync_time)
      """)
  void saveFinance(@Param("r") MaterialScrapRef row,@Param("month") String month);

  @org.apache.ibatis.annotations.SelectProvider(type=MonthlyScrapRefSql.class, method="settlement")
  java.util.List<MaterialScrapRef> forSettlementMonth(@Param("unit") String unit, @Param("month") String month,
      @Param("date") java.time.LocalDate date, @Param("codes") java.util.Collection<String> codes);

  @org.apache.ibatis.annotations.SelectProvider(type=MonthlyScrapRefSql.class, method="mybatis")
  java.util.List<MaterialScrapRef> forMonth(@Param("unit") String unit, @Param("month") String month,
      @Param("date") java.time.LocalDate date, @Param("codes") java.util.Collection<String> codes);
}
