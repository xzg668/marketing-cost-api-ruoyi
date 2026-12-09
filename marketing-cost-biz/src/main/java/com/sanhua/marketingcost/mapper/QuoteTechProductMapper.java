package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface QuoteTechProductMapper extends BaseMapper<QuoteTechProduct> {
  String OWN_MODULES = "SELECT 1 FROM lp_quote_tech_module vm WHERE vm.product_id=product.id "
      + "AND vm.required_flag=1 AND vm.assignee_user_id=#{userId} ";
  String WORKBENCH_STATUS = "CASE WHEN #{accessMode}='ASSIGNEE' THEN CASE "
      + "WHEN NOT EXISTS (" + OWN_MODULES + ") THEN task.task_status "
      + "WHEN NOT EXISTS (" + OWN_MODULES + "AND vm.module_status NOT IN ('SUBMITTED','APPROVED')) THEN 'SUBMITTED' "
      + "WHEN EXISTS (" + OWN_MODULES + "AND vm.module_status='FROZEN') THEN 'PREPARED' "
      + "WHEN EXISTS (" + OWN_MODULES + "AND vm.module_status='RETURNED') THEN 'PARTIALLY_RETURNED' "
      + "WHEN EXISTS (" + OWN_MODULES + "AND vm.module_status IN ('READY','EDITING')) THEN 'IN_PROGRESS' "
      + "ELSE 'PENDING' END "
      + "WHEN task.task_status IN ('UNASSIGNED','RETURN_PENDING','PARTIALLY_RETURNED','CANCELLED') THEN task.task_status "
      + "WHEN EXISTS (SELECT 1 FROM lp_quote_tech_submission vs WHERE vs.product_id=product.id "
      + "AND vs.sent_at IS NOT NULL AND vs.submission_status IN ('SENT','APPROVED','RETURNED')) THEN 'SUBMITTED' "
      + "ELSE 'PENDING' END";


  @Insert("""
      INSERT INTO lp_quote_tech_product (
        task_id,oa_form_item_id,level_no,material_no,product_name,source_model,source_spec,
        quote_no,accounting_month,source_snapshot_json,source_fingerprint,product_status,
        active_flag,active_lock_key,row_version,content_schema_version)
      VALUES (
        #{product.taskId},#{product.oaFormItemId},#{product.levelNo},#{product.materialNo},
        #{product.productName},#{product.sourceModel},#{product.sourceSpec},#{product.quoteNo},
        #{product.accountingMonth},#{product.sourceSnapshotJson},#{product.sourceFingerprint},
        #{product.productStatus},#{product.activeFlag},#{product.activeLockKey},
        #{product.rowVersion},#{product.contentSchemaVersion})
      ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)
      """)
  @Options(useGeneratedKeys = true, keyProperty = "product.id")
  int insertOrGetActive(@Param("product") QuoteTechProduct product);

  String WORKING_PRODUCT = "SELECT product.*, " + QuoteTechTaskScope.TASK_MONTH
      + " AS working_month FROM lp_quote_tech_product product JOIN lp_quote_tech_task task ON task.id=product.task_id ";

  @org.apache.ibatis.annotations.Results(id="workingProduct", value={
      @org.apache.ibatis.annotations.Result(column="working_month",property="accountingMonth")})
  @Select(WORKING_PRODUCT + "WHERE product.id=#{id}")
  QuoteTechProduct selectWorkingProduct(long id);

  @org.apache.ibatis.annotations.ResultMap("workingProduct")
  @Select(WORKING_PRODUCT + "WHERE product.oa_form_item_id=#{oaFormItemId} AND task.active_flag=1 "
      + "AND product.active_flag=1 AND " + QuoteTechTaskScope.VISIBLE_TASK + " AND (" + QuoteTechTaskScope.TASK_MONTH + ")=#{accountingMonth} LIMIT 1")
  QuoteTechProduct selectActiveByItemAndMonth(
      @Param("oaFormItemId") Long oaFormItemId,
      @Param("accountingMonth") String accountingMonth);

  @Select("""
      SELECT *
        FROM lp_quote_tech_product
       WHERE oa_form_item_id = #{oaFormItemId}
         AND accounting_month = #{accountingMonth}
         AND active_flag = 1
       ORDER BY id
      """)
  List<QuoteTechProduct> selectActiveCandidatesByItemAndMonth(
      @Param("oaFormItemId") Long oaFormItemId,
      @Param("accountingMonth") String accountingMonth);

  @org.apache.ibatis.annotations.ResultMap("workingProduct")
  @Select(WORKING_PRODUCT + "WHERE product.id=#{productId} FOR UPDATE")
  QuoteTechProduct selectByIdForUpdate(@Param("productId") Long productId);

  @org.apache.ibatis.annotations.ResultMap("workingProduct")
  @Select(WORKING_PRODUCT + "WHERE product.task_id=#{taskId} ORDER BY product.level_no,product.oa_form_item_id,product.id")
  List<QuoteTechProduct> selectByTaskId(@Param("taskId") Long taskId);

  @org.apache.ibatis.annotations.ResultMap("workingProduct")
  @Select(WORKING_PRODUCT + "WHERE product.task_id=#{taskId} AND product.active_flag=1 ORDER BY product.level_no,product.oa_form_item_id,product.id FOR UPDATE")
  List<QuoteTechProduct> selectActiveByTaskIdForUpdate(@Param("taskId") Long taskId);

  @Select({
      "<script>",
      "SELECT COUNT(*)",
      "FROM lp_quote_tech_product product",
      "JOIN lp_quote_tech_task task ON task.id=product.task_id",
      "WHERE product.active_flag=1 AND task.active_flag=1 AND " + QuoteTechTaskScope.VISIBLE_TASK,
      "<if test='@com.sanhua.marketingcost.security.QuoteVisibilityContext@restricted()'>",
      "<bind name='quoteVisibilityCondition' value='@com.sanhua.marketingcost.security.QuoteVisibilityContext@formCondition(\"qvf\")'/>",
      "AND EXISTS (SELECT 1 FROM oa_form qvf WHERE qvf.id=task.oa_form_id AND qvf.deleted=0 AND ${quoteVisibilityCondition})",
      "</if>",
      "<if test='oaNo != null'>AND task.oa_no=#{oaNo}</if>",
      "<if test='oaFormItemId != null'>AND product.oa_form_item_id=#{oaFormItemId}</if>",
      "<if test='taskStatus != null and taskStatus != \"\"'>",
      "AND (" + WORKBENCH_STATUS + ")=#{taskStatus}",
      "</if>",
      "<if test='accountingMonth != null and accountingMonth != \"\"'>",
      QuoteTechTaskScope.WORKBENCH_MONTH,
      "</if>",
      "<if test='keyword != null and keyword != \"\"'>",
      "AND (task.task_no LIKE CONCAT('%',#{keyword},'%')",
      "OR task.oa_no LIKE CONCAT('%',#{keyword},'%')",
      "OR product.quote_no LIKE CONCAT('%',#{keyword},'%')",
      "OR product.material_no LIKE CONCAT('%',#{keyword},'%')",
      "OR product.product_name LIKE CONCAT('%',#{keyword},'%')",
      "OR product.source_model LIKE CONCAT('%',#{keyword},'%'))",
      "</if>",
      "<choose>",
      "<when test='accessMode == \"ALL\"'></when>",
      "<when test='accessMode == \"FINANCE\"'>AND task.business_unit_type=#{businessUnitType}</when>",
      "<otherwise>AND ((task.assignee_user_id=#{userId} AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_module fm JOIN lp_quote_tech_product fp ON fp.id=fm.product_id WHERE fp.task_id=task.id AND fp.active_flag=1 AND fm.required_flag=1 AND fm.assignee_user_id IS NOT NULL)) OR EXISTS (SELECT 1 FROM lp_quote_tech_module am JOIN lp_quote_tech_product ap ON ap.id=am.product_id WHERE ap.task_id=task.id AND ap.active_flag=1 AND am.required_flag=1 AND am.assignee_user_id=#{userId}))</otherwise>",
      "</choose>",
      "</script>"
  })
  long countAccessibleWorkbenchRows(
      @Param("accessMode") String accessMode,
      @Param("userId") Long userId,
      @Param("businessUnitType") String businessUnitType,
      @Param("taskStatus") String taskStatus,
      @Param("accountingMonth") String accountingMonth,
      @Param("keyword") String keyword, @Param("oaNo") String oaNo, @Param("oaFormItemId") Long oaFormItemId);

  @org.apache.ibatis.annotations.ResultMap("workingProduct")
  @Select({
      "<script>",
      WORKING_PRODUCT,
      "WHERE product.active_flag=1 AND task.active_flag=1 AND " + QuoteTechTaskScope.VISIBLE_TASK,
      "<if test='@com.sanhua.marketingcost.security.QuoteVisibilityContext@restricted()'>",
      "<bind name='quoteVisibilityCondition' value='@com.sanhua.marketingcost.security.QuoteVisibilityContext@formCondition(\"qvf\")'/>",
      "AND EXISTS (SELECT 1 FROM oa_form qvf WHERE qvf.id=task.oa_form_id AND qvf.deleted=0 AND ${quoteVisibilityCondition})",
      "</if>",
      "<if test='oaNo != null'>AND task.oa_no=#{oaNo}</if>",
      "<if test='oaFormItemId != null'>AND product.oa_form_item_id=#{oaFormItemId}</if>",
      "<if test='taskStatus != null and taskStatus != \"\"'>",
      "AND (" + WORKBENCH_STATUS + ")=#{taskStatus}",
      "</if>",
      "<if test='accountingMonth != null and accountingMonth != \"\"'>",
      QuoteTechTaskScope.WORKBENCH_MONTH,
      "</if>",
      "<if test='keyword != null and keyword != \"\"'>",
      "AND (task.task_no LIKE CONCAT('%',#{keyword},'%')",
      "OR task.oa_no LIKE CONCAT('%',#{keyword},'%')",
      "OR product.quote_no LIKE CONCAT('%',#{keyword},'%')",
      "OR product.material_no LIKE CONCAT('%',#{keyword},'%')",
      "OR product.product_name LIKE CONCAT('%',#{keyword},'%')",
      "OR product.source_model LIKE CONCAT('%',#{keyword},'%'))",
      "</if>",
      "<choose>",
      "<when test='accessMode == \"ALL\"'></when>",
      "<when test='accessMode == \"FINANCE\"'>AND task.business_unit_type=#{businessUnitType}</when>",
      "<otherwise>AND ((task.assignee_user_id=#{userId} AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_module fm JOIN lp_quote_tech_product fp ON fp.id=fm.product_id WHERE fp.task_id=task.id AND fp.active_flag=1 AND fm.required_flag=1 AND fm.assignee_user_id IS NOT NULL)) OR EXISTS (SELECT 1 FROM lp_quote_tech_module am JOIN lp_quote_tech_product ap ON ap.id=am.product_id WHERE ap.task_id=task.id AND ap.active_flag=1 AND am.required_flag=1 AND am.assignee_user_id=#{userId}))</otherwise>",
      "</choose>",
      "ORDER BY task.updated_at DESC,task.id DESC,product.level_no,product.oa_form_item_id,product.id",
      "LIMIT #{offset},#{size}",
      "</script>"
  })
  List<QuoteTechProduct> selectAccessibleWorkbenchPage(
      @Param("accessMode") String accessMode,
      @Param("userId") Long userId,
      @Param("businessUnitType") String businessUnitType,
      @Param("taskStatus") String taskStatus,
      @Param("accountingMonth") String accountingMonth,
      @Param("keyword") String keyword,
      @Param("oaNo") String oaNo,
      @Param("oaFormItemId") Long oaFormItemId,
      @Param("offset") int offset,
      @Param("size") int size);

  @Update("""
      UPDATE lp_quote_tech_product
         SET active_flag=0,active_lock_key=NULL,row_version=row_version+1,
             updated_at=#{changedAt}
       WHERE task_id=#{taskId} AND active_flag=1
      """)
  int deactivateByTaskId(
      @Param("taskId") Long taskId, @Param("changedAt") LocalDateTime changedAt);

  @Update("""
      UPDATE lp_quote_tech_product
         SET product_status = #{product.productStatus},
             current_edit_version_id = #{product.currentEditVersionId},
             latest_submitted_version_id = #{product.latestSubmittedVersionId},
             effective_version_id = #{product.effectiveVersionId},
             effective_review_round = #{product.effectiveReviewRound},
             effective_at = #{product.effectiveAt},
             row_version = row_version + 1,
             updated_at = #{updatedAt}
       WHERE id = #{product.id}
         AND row_version = #{expectedVersion}
         AND active_flag = 1
      """)
  int updatePointersWithVersion(
      @Param("product") QuoteTechProduct product,
      @Param("expectedVersion") int expectedVersion,
      @Param("updatedAt") LocalDateTime updatedAt);

  @Update("""
      UPDATE lp_quote_tech_product
         SET current_edit_version_id=#{draftVersionId},
             product_status='EDITING',
             row_version=row_version+1,
             updated_at=#{updatedAt}
       WHERE id=#{productId}
         AND row_version=#{expectedVersion}
         AND active_flag=1
      """)
  int updateProfileDraftWithVersion(
      @Param("productId") Long productId,
      @Param("draftVersionId") Long draftVersionId,
      @Param("expectedVersion") int expectedVersion,
      @Param("updatedAt") LocalDateTime updatedAt);
  default long countAccessibleWorkbenchRows(String accessMode,Long userId,String businessUnitType,String taskStatus,
      String accountingMonth,String keyword,String oaNo) {
    return countAccessibleWorkbenchRows(accessMode,userId,businessUnitType,taskStatus,accountingMonth,keyword,oaNo,null);
  }
  default List<QuoteTechProduct> selectAccessibleWorkbenchPage(String accessMode,Long userId,String businessUnitType,String taskStatus,
      String accountingMonth,String keyword,String oaNo,int offset,int size) {
    return selectAccessibleWorkbenchPage(accessMode,userId,businessUnitType,taskStatus,accountingMonth,keyword,oaNo,null,offset,size);
  }

}
