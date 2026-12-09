package com.sanhua.marketingcost.mapper;

/** 普通报价在首次成功核算前以报价产品行为补录身份。月调价有独立版本。 */
public final class QuoteTechTaskScope {
  private QuoteTechTaskScope() {}

  public static final String NO_SUCCESS = "NOT EXISTS (SELECT 1 FROM lp_quote_cost_run_version cv "
      + "WHERE cv.oa_form_item_id=";
  public static final String SUCCESS_FILTER = " AND (cv.reprice_no IS NULL OR cv.reprice_no='') "
      + "AND cv.status IN ('SUCCESS','CONFIRMED','HISTORY','STALE') AND cv.trial_finished_at IS NOT NULL AND cv.total_cost IS NOT NULL)";

  public static final String UNCALCULATED_TASK = NO_SUCCESS + "task.oa_form_item_id" + SUCCESS_FILTER;
  public static final String UNCALCULATED_ITEM = NO_SUCCESS + "i.id" + SUCCESS_FILTER;
  public static final String CONFIRMED = "(SELECT CONVERT(MAX(b.pricing_month) USING utf8mb4) COLLATE utf8mb4_unicode_ci FROM lp_monthly_reprice_batch b "
      + "WHERE b.contract_version=1 AND b.confirmed_at IS NOT NULL AND b.business_unit_type=BINARY ";
  public static final String CONFIRMED_TASK_MONTH = CONFIRMED + "task.business_unit_type)";
  public static final String TASK_MONTH = "CASE WHEN task.active_flag=1 AND " + UNCALCULATED_TASK
      + " THEN COALESCE(" + CONFIRMED_TASK_MONTH + ",task.accounting_month) ELSE task.accounting_month END";
  // 相同产品旧月份的空占位只在确有另一个办理任务时退出。任何办理痕迹均受保护。
  public static final String VISIBLE_TASK = """
      NOT (task.task_status='UNASSIGNED' AND task.assignee_user_id IS NULL
        AND task.oa_dispatch_message_id IS NULL AND task.external_task_id IS NULL
        AND EXISTS (SELECT 1 FROM lp_quote_tech_task other
          WHERE other.oa_form_item_id=task.oa_form_item_id AND other.active_flag=1
            AND other.accounting_month!=task.accounting_month
            AND (other.assignee_user_id IS NOT NULL OR other.accounting_month>task.accounting_month)
            AND NOT EXISTS (SELECT 1 FROM lp_quote_cost_run_version cv
              WHERE cv.oa_form_item_id=task.oa_form_item_id AND (cv.reprice_no IS NULL OR cv.reprice_no='')
                AND cv.status IN ('SUCCESS','CONFIRMED','HISTORY','STALE') AND cv.total_cost IS NOT NULL
                AND cv.trial_finished_at IS NOT NULL AND GREATEST(task.created_at,other.created_at)>=cv.created_at))
        AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_oa_recipient r WHERE r.task_id=task.id)
        AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_submission s WHERE s.task_id=task.id)
        AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_product p JOIN lp_quote_tech_data_version v ON v.product_id=p.id
          WHERE p.task_id=task.id)
        AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_product p JOIN lp_quote_tech_module m ON m.product_id=p.id
          WHERE p.task_id=task.id AND (m.current_version_id IS NOT NULL OR m.assignee_user_id IS NOT NULL
            OR EXISTS (SELECT 1 FROM lp_quote_tech_shared_module o WHERE o.owner_module_id=m.id)
            OR EXISTS (SELECT 1 FROM lp_quote_tech_price_claim c WHERE c.owner_module_id=m.id))))
      """;
  public static final String WORKBENCH_MONTH = "AND (" + TASK_MONTH + ")=#{accountingMonth}";
}
