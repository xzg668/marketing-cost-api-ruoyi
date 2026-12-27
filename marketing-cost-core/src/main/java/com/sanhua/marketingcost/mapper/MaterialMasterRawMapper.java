package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.dto.CostRunFeeQuery.U9PropertyModel;
import com.sanhua.marketingcost.dto.CostRunFeeQuery.ManufactureModel;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** T15：U9 staging 表 mapper。料品主档按组织 + 料号维护当前有效行。 */
@Mapper
public interface MaterialMasterRawMapper extends BaseMapper<MaterialMasterRaw> {

  /** 核算按报价料号和 U9 料品组织读取当前有效的中台产品属性。 */
  @Select("SELECT product_attr FROM lp_material_master_raw "
      + "WHERE organization_code = #{organizationCode} AND material_code = #{materialCode} "
      + "AND active_flag = 1")
  String selectActiveProductAttr(
      @Param("materialCode") String materialCode,
      @Param("organizationCode") String organizationCode);

  /** 制造费用率只认当前组织的完整型号。先判唯一，再比对事业部，不按事业部预筛。 */
  @Select("""
      <script>
      <foreach collection="queries" item="q" separator=" UNION ALL ">
        (SELECT material_code, material_model, organization_code, material_name,
                production_division, production_category
         FROM lp_material_master_raw
         WHERE active_flag=1 AND organization_code=#{q.organizationCode}
           AND LEFT(TRIM(material_model),8)=LEFT(#{q.model},8)
           AND BINARY TRIM(material_model)=BINARY #{q.model}
         LIMIT 2)
      </foreach>
      </script>
      """)
  List<MaterialMasterRaw> selectManufactureModels(@Param("queries") List<ManufactureModel> queries);

  record ModelAttribute(String model, String organizationCode, String productAttr) {}

  /** 同组织成品、裸品精确匹配。保留所有不同属性，不能截取前几行后判断是否一致。 */
  @Select("""
      <script>
      <foreach collection="queries" item="q" separator=" UNION ALL ">
        SELECT DISTINCT #{q.model} AS model, #{q.organizationCode} AS organization_code,
               TRIM(product_attr) AS product_attr
          FROM lp_material_master_raw
         WHERE active_flag=1 AND organization_code=#{q.organizationCode}
           AND (main_category_code LIKE '10%' OR main_category_code LIKE '11%')
           AND LEFT(TRIM(material_model),8)=LEFT(#{q.model},8) AND TRIM(material_model)=#{q.model}
           AND product_attr IS NOT NULL AND TRIM(product_attr) != ''
      </foreach>
      ORDER BY organization_code, model, product_attr
      </script>
      """)
  List<ModelAttribute> selectModelAttributes(@Param("queries") List<U9PropertyModel> queries);

  /** 产品属性对照表使用的U9裸品码；按同一料品组织读取当前有效记录。 */
  @Select("SELECT bare_code FROM lp_material_master_raw "
      + "WHERE organization_code = #{organizationCode} AND material_code = #{materialCode} "
      + "AND active_flag = 1")
  String selectActiveBareCode(
      @Param("materialCode") String materialCode,
      @Param("organizationCode") String organizationCode);

  /** U9 成品主分类为 10、裸品为 11；不把同型号零部件混入成品候选。 */
  @Select({
      "<script>",
      "SELECT * FROM lp_material_master_raw WHERE active_flag=1 AND organization_code=#{organizationCode}",
      "AND (main_category_code LIKE '10%' OR main_category_code LIKE '11%')",
      "<choose>",
      "<when test='searchBy == \"CODE\"'>AND material_code=#{keyword}</when>",
      "<when test='exactModel'>AND LEFT(TRIM(material_model),8)=LEFT(#{keyword},8) AND TRIM(material_model)=#{keyword}</when>",
      "<otherwise>AND LOCATE(#{keyword},material_model)>0</otherwise>",
      "</choose>",
      "ORDER BY material_code LIMIT #{limit}",
      "</script>"
  })
  List<MaterialMasterRaw> selectNetLossProducts(@Param("searchBy") String searchBy, @Param("keyword") String keyword,
      @Param("exactModel") boolean exactModel, @Param("organizationCode") String organizationCode, @Param("limit") int limit);

  /** 查 staging 指定组织的最近一次导入流水，仅用于追溯展示；无数据返 null。 */
  @Select({
      "<script>",
      "SELECT import_batch_id",
      "FROM lp_material_master_raw",
      "WHERE active_flag = 1",
      "  AND organization_code = #{organizationCode}",
      "<if test='sourceType != null and sourceType != \"\"'>",
      "  AND source_type = #{sourceType}",
      "</if>",
      "ORDER BY import_batch_id DESC LIMIT 1",
      "</script>"
  })
  String selectLatestActiveBatchId(
      @Param("sourceType") String sourceType,
      @Param("organizationCode") String organizationCode);

  /** 兼容旧调用入口已废弃；必须显式传 organizationCode。 */
  default String selectLatestActiveBatchId(String sourceType) {
    throw new IllegalArgumentException("读取 U9 料品档案必须显式传入 organizationCode");
  }

  /** 兼容旧调用入口已废弃；必须显式传 organizationCode。 */
  default String selectLatestBatchId() {
    throw new IllegalArgumentException("读取 U9 料品档案必须显式传入 organizationCode");
  }

  /**
   * 按当前有效组织读取指定料号。
   *
   * <p>raw 表按 organization_code + material_code 保持当前态唯一；导入流水只用于追溯本行最近一次来源。
   */
  @Select({
      "<script>",
      "SELECT *",
      "FROM lp_material_master_raw",
      "WHERE active_flag = 1",
      "  AND organization_code = #{organizationCode}",
      "<if test='sourceType != null and sourceType != \"\"'>",
      "  AND source_type = #{sourceType}",
      "</if>",
      "  AND material_code IN",
      "  <foreach collection='codes' item='code' open='(' separator=',' close=')'>",
      "    #{code}",
      "  </foreach>",
      "</script>"
  })
  List<MaterialMasterRaw> selectByLatestBatchAndCodes(
      @Param("codes") Collection<String> codes,
      @Param("sourceType") String sourceType,
      @Param("organizationCode") String organizationCode);

  /** 仅用于报价组织识别前补全缺失品名；不跨组织读取 BOM、价格或其他料品属性。 */
  @Select("SELECT DISTINCT material_name FROM lp_material_master_raw "
      + "WHERE active_flag = 1 AND material_code = #{materialCode} "
      + "AND organization_code IN ('COMMERCIAL', 'PLATE')")
  List<String> selectActiveNamesForQuoteOrganization(@Param("materialCode") String materialCode);

  /** 产品属性 A-E 导入：跨当前有效组织查生产事业部，由调用方识别空值或冲突值。 */
  @Select({
      "<script>",
      "SELECT material_code, organization_code, production_division",
      "FROM lp_material_master_raw",
      "WHERE active_flag = 1",
      "  AND material_code IN",
      "  <foreach collection='codes' item='code' open='(' separator=',' close=')'>",
      "    #{code}",
      "  </foreach>",
      "ORDER BY material_code, organization_code",
      "</script>"
  })
  List<MaterialMasterRaw> selectActiveProductionDivisionsByCodes(
      @Param("codes") Collection<String> codes);

  /** 兼容旧调用入口已废弃；必须显式传 organizationCode。 */
  default List<MaterialMasterRaw> selectByLatestBatchAndCodes(
      Collection<String> codes, String sourceType) {
    throw new IllegalArgumentException("读取 U9 料品档案必须显式传入 organizationCode");
  }

  /**
   * 报价核算 BOM 子件选择器：按当前有效组织，从料号、品名、型号做统一模糊搜索。
   *
   * <p>选择器必须读取 raw 当前有效行，才能带出 U9 单位、材质、形态属性等未必已同步到主档的字段。
   */
  @Select({
      "<script>",
      "SELECT *",
      "FROM lp_material_master_raw",
      "WHERE active_flag = 1",
      "  AND organization_code = #{organizationCode}",
      "<if test='sourceType != null and sourceType != \"\"'>",
      "  AND source_type = #{sourceType}",
      "</if>",
      "<if test='keyword != null and keyword != \"\"'>",
      "  AND (",
      "    material_code LIKE CONCAT('%', #{keyword}, '%')",
      "    OR material_name LIKE CONCAT('%', #{keyword}, '%')",
      "    OR material_spec LIKE CONCAT('%', #{keyword}, '%')",
      "    OR material_model LIKE CONCAT('%', #{keyword}, '%')",
      "    OR drawing_no LIKE CONCAT('%', #{keyword}, '%')",
      "  )",
      "</if>",
      "ORDER BY material_code ASC",
      "LIMIT #{limit}",
      "</script>"
  })
  List<MaterialMasterRaw> selectOptionsByLatestBatchKeyword(
      @Param("keyword") String keyword,
      @Param("sourceType") String sourceType,
      @Param("organizationCode") String organizationCode,
      @Param("limit") int limit);

  /** 先找当前组织的完整料号和型号，型号前缀仅用于命中索引。 */
  @Select("""
      SELECT material_code, material_name, material_model, material_spec, unit, shape_attr
      FROM lp_material_master_raw
      WHERE active_flag=1 AND organization_code=#{organization}
        AND (material_code=#{term} OR (LEFT(TRIM(material_model),8)=LEFT(#{term},8) AND TRIM(material_model)=#{term}))
      ORDER BY material_code LIMIT #{limit}
      """)
  List<MaterialMasterRaw> selectExactTechnicalOptions(@Param("term") String term,
      @Param("organization") String organization, @Param("limit") int limit);

  /** 参考成品、换件和新增下级共用。先在当前组织内匹配，再截取候选，型号中的 % 和 _ 按原字符查询。 */
  @Select("""
      SELECT material_code, material_name, material_model, material_spec, unit, shape_attr
      FROM lp_material_master_raw
      WHERE active_flag=1 AND organization_code=#{organization}
        AND (LOCATE(#{term}, material_code)>0 OR LOCATE(#{term}, material_model)>0
          OR LOCATE(#{term}, material_name)>0)
      ORDER BY CASE WHEN material_code=#{term} THEN 0 WHEN TRIM(material_model)=#{term} THEN 1
                    WHEN material_name=#{term} THEN 2 ELSE 3 END, material_code
      LIMIT 50
      """)
  List<MaterialMasterRaw> selectTechnicalBomOptions(@Param("term") String term,
      @Param("organization") String organization);

  /** 仅供技术员选料。按字面搜索，不能用于自动匹配、参考成品或定价。 */
  @Select("""
      SELECT material_code, material_name, material_model, material_spec, global_seg_4_material, drawing_no, unit, shape_attr
      FROM lp_material_master_raw
      WHERE active_flag=1 AND organization_code=#{organization}
        AND (LOCATE(#{keyword}, material_code)>0 OR LOCATE(#{keyword}, material_model)>0
          OR LOCATE(#{keyword}, drawing_no)>0 OR LOCATE(#{keyword}, material_name)>0
          OR LOCATE(#{keyword}, material_spec)>0 OR LOCATE(#{keyword}, global_seg_4_material)>0)
      ORDER BY CASE WHEN material_code=#{keyword} THEN 0 WHEN material_model=#{keyword} THEN 1
                    WHEN drawing_no=#{keyword} THEN 2 WHEN material_name=#{keyword} THEN 3
                    WHEN LOCATE(#{keyword},material_name)>0 THEN 4 ELSE 5 END, material_code
      LIMIT 50
      """)
  List<MaterialMasterRaw> selectDrawingPartSuggestions(@Param("keyword") String keyword,
      @Param("organization") String organization);

  /** 产品取图候选；业务层依次选择料号、型号加规格或仅型号，不使用报价图号约束。 */
  @Select({
      "<script>",
      "SELECT * FROM lp_material_master_raw",
      "WHERE active_flag = 1 AND organization_code = #{organizationCode}",
      "<if test='materialCode != null'>AND material_code = #{materialCode}</if>",
      "<if test='model != null'>",
      "  AND LEFT(TRIM(material_model), 8) = LEFT(#{model}, 8)",
      "  AND BINARY UPPER(TRIM(material_model)) = UPPER(#{model})",
      "</if>",
      "<if test='specification != null'>AND BINARY UPPER(TRIM(material_spec)) = UPPER(#{specification})</if>",
      "<if test='materialCode == null and model == null'>AND 1 = 0</if>",
      "ORDER BY material_code",
      "</script>"
  })
  List<MaterialMasterRaw> selectDrawingProductCandidates(
      @Param("materialCode") String materialCode, @Param("model") String model,
      @Param("specification") String specification, @Param("organizationCode") String organizationCode);

  /** 配方中的标识可以是采购料号、型号或完整规格；限定当前组织，不按品名联想。 */
  @Select("""
      <script>
      SELECT * FROM lp_material_master_raw WHERE organization_code=#{organizationCode} AND active_flag=1
        AND shape_attr IN ('采购件','采购','PURCHASE')
        AND <foreach collection="models" item="model" open="(" separator=" OR " close=")">
          (material_code=#{model} OR TRIM(material_model)=#{model} OR TRIM(material_spec)=#{model})
        </foreach>
      ORDER BY material_code
      </script>
      """)
  List<MaterialMasterRaw> selectDrawingRecipeCandidates(@Param("models") Collection<String> models,
      @Param("organizationCode") String organizationCode);

  /** 只查图号，保留同图号的全部候选。 */
  @Select({
      "<script>",
      "SELECT * FROM lp_material_master_raw",
      "WHERE active_flag = 1 AND organization_code = #{organizationCode}",
      "AND BINARY UPPER(TRIM(drawing_no)) IN",
      "<foreach collection='drawingCodes' item='code' open='(' separator=',' close=')'>#{code}</foreach>",
      "ORDER BY material_code",
      "</script>"
  })
  List<MaterialMasterRaw> selectByDrawingNumbers(
      @Param("drawingCodes") Collection<String> drawingCodes,
      @Param("organizationCode") String organizationCode);

  /** 仅为未命中的明细按完整规格批量取候选。TRIM 表达式可复用现有规格索引。 */
  @Select("""
      <script>
      SELECT * FROM lp_material_master_raw
      WHERE active_flag = 1 AND organization_code = #{organizationCode}
        AND TRIM(material_spec) IN
        <foreach collection="specifications" item="spec" open="(" separator="," close=")">#{spec}</foreach>
      </script>
      """)
  List<MaterialMasterRaw> selectDrawingSpecificationCandidates(
      @Param("specifications") Collection<String> specifications,
      @Param("organizationCode") String organizationCode);

  /** 电子图库待处理页主动搜索；空关键字由服务层直接返回空集合，SQL 不允许跨字段预加载。 */
  @Select({
      "<script>",
      "SELECT *",
      "FROM lp_material_master_raw",
      "WHERE active_flag = 1",
      "  AND organization_code = #{organizationCode}",
      "<if test='sourceType != null and sourceType != \"\"'>",
      "  AND source_type = #{sourceType}",
      "</if>",
      "  AND",
      "  <choose>",
      "    <when test='searchType == \"DRAWING_NO\"'>drawing_no LIKE CONCAT('%', #{keyword}, '%')</when>",
      "    <when test='searchType == \"MATERIAL_CODE\"'>material_code LIKE CONCAT('%', #{keyword}, '%')</when>",
      "    <when test='searchType == \"MATERIAL_NAME\"'>material_name LIKE CONCAT('%', #{keyword}, '%')</when>",
      "    <otherwise>1 = 0</otherwise>",
      "  </choose>",
      "ORDER BY material_code ASC",
      "LIMIT #{limit}",
      "</script>"
  })
  List<MaterialMasterRaw> selectElectronicDrawingOptions(
      @Param("searchType") String searchType,
      @Param("keyword") String keyword,
      @Param("sourceType") String sourceType,
      @Param("organizationCode") String organizationCode,
      @Param("limit") int limit);

  /** 兼容旧调用入口已废弃；必须显式传 organizationCode。 */
  default List<MaterialMasterRaw> selectOptionsByLatestBatchKeyword(
      String keyword, String sourceType, int limit) {
    throw new IllegalArgumentException("读取 U9 料品档案必须显式传入 organizationCode");
  }

  /**
   * 只识别当前产品实际涉及的包装组件父件，不读取该组织全部包装组件。
   *
   * <p>包装组件父件常是 U9 虚拟件，不一定同步到主表；必须查 raw，且要限定组织。
   */
  @Select({
      "<script>",
      "SELECT material_code",
      "FROM lp_material_master_raw",
      "WHERE active_flag = 1",
      "  AND organization_code = #{organizationCode}",
      "  AND main_category_name = #{mainCategoryName}",
      "<choose>",
      "<when test='codes != null and !codes.isEmpty()'>",
      "AND material_code IN",
      "<foreach collection='codes' item='code' open='(' separator=',' close=')'>#{code}</foreach>",
      "</when>",
      "<otherwise>AND 1 = 0</otherwise>",
      "</choose>",
      "</script>"
  })
  List<MaterialMasterRaw> selectPackageComponentParentsByCodes(
      @Param("mainCategoryName") String mainCategoryName,
      @Param("codes") Collection<String> codes,
      @Param("organizationCode") String organizationCode);
}
