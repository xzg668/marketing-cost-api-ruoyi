package com.sanhua.marketingcost.service.reprice.report;

import com.sanhua.marketingcost.security.QuoteVisibilityContext;

/** Queries on saved source identities. Bound versions and owning OA lines are checked on both sides. */
final class FinancialReportSourceSql {
  private FinancialReportSourceSql() {}

  static final String COMPLETE = """
      v.status IN ('SUCCESS','CONFIRMED','HISTORY','VOIDED','STALE')
      AND v.trial_finished_at IS NOT NULL AND v.total_cost IS NOT NULL
      AND v.part_item_count>0 AND v.cost_item_count>0
      AND v.part_item_count=(SELECT COUNT(*) FROM lp_cost_run_part_item p WHERE p.cost_run_version_id=v.id)
      AND v.cost_item_count=(SELECT COUNT(*) FROM lp_cost_run_cost_item k WHERE k.cost_run_version_id=v.id)
      """;
  static final String LEGACY_SOURCE =
      "JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(t.request_snapshot_json),t.request_snapshot_json,NULL),'$.sourceCostVersionId'))";
  static String eligibleBatch() {
    return """
        b.business_unit_type=:unit AND b.pricing_month=:target
        AND (:review OR b.confirmed_at IS NOT NULL OR (b.contract_version IS NULL AND b.status='CONFIRMED'))
        """;
  }

  static String origins() {
    return """
        WITH frozen AS (
          SELECT q.* FROM lp_monthly_first_quote q JOIN lp_quote_month_close c
            ON c.id=q.close_revision AND c.active_period_month=q.period_month
          WHERE q.business_unit_type=:unit AND q.period_month IN (:base,:target)
        ), captured AS (
          SELECT s.source_cost_version_id AS id,CONVERT(s.oa_no USING utf8mb4) COLLATE utf8mb4_bin AS oa_no,s.oa_form_item_id
          FROM lp_monthly_reprice_batch b JOIN lp_monthly_reprice_source s ON s.batch_id=b.id
          WHERE b.scope_version=1 AND %1$s
          UNION ALL
          SELECT orig.id,CONVERT(t.oa_no USING utf8mb4) COLLATE utf8mb4_bin,t.oa_form_item_id FROM lp_monthly_reprice_batch b JOIN lp_cost_run_task t
            ON t.source_no=b.reprice_no AND t.scene='MONTHLY_REPRICE' AND t.business_unit_type=b.business_unit_type
            AND t.pricing_month=b.pricing_month
          JOIN lp_quote_cost_run_version orig ON orig.id=CAST(%2$s AS UNSIGNED)
            AND BINARY %2$s=BINARY CAST(orig.id AS CHAR)
          WHERE b.scope_version IS NULL AND %1$s
        ), origins AS (
          SELECT q.product_code,q.first_oa_no AS oa,q.first_item_id AS item,q.first_quoted_at AS first_at,
            q.effective_version_id AS source_id,q.period_month AS origin_month,
            CASE WHEN q.period_month=:base THEN 0 ELSE 1 END AS priority FROM frozen q
          UNION ALL
          SELECT CONVERT(v.product_code USING utf8mb4) COLLATE utf8mb4_bin,
            CONVERT(v.oa_no USING utf8mb4) COLLATE utf8mb4_bin,v.oa_form_item_id,
            COALESCE((SELECT MIN(COALESCE(h.trial_finished_at,h.confirmed_at,h.created_at))
              FROM lp_quote_cost_run_version h WHERE h.oa_form_item_id=v.oa_form_item_id
                AND BINARY h.oa_no=BINARY v.oa_no AND h.business_unit_type=:unit
                AND h.pricing_month=v.pricing_month AND BINARY h.product_code=BINARY v.product_code
                AND (h.reprice_no IS NULL OR h.reprice_no='') AND h.total_cost IS NOT NULL
                AND h.status IN ('SUCCESS','CONFIRMED','HISTORY')),v.trial_finished_at),
            v.id,CONVERT(v.pricing_month USING utf8mb4) COLLATE utf8mb4_bin,2
          FROM captured s JOIN lp_quote_cost_run_version v ON v.id=s.id AND v.business_unit_type=:unit
            AND v.oa_form_item_id=s.oa_form_item_id AND BINARY v.oa_no=BINARY s.oa_no
          WHERE v.product_code<>'' AND %3$s
            AND NOT EXISTS(SELECT 1 FROM frozen f WHERE BINARY f.product_code=BINARY v.product_code)
        ), chosen AS (
          SELECT origins.*,ROW_NUMBER() OVER(PARTITION BY BINARY product_code
            ORDER BY priority,first_at,item,source_id) AS pos FROM origins
        )
        SELECT chosen.product_code,chosen.oa,chosen.item,chosen.first_at,chosen.source_id,
               chosen.origin_month,chosen.priority,
               CASE WHEN %4$s THEN v.id END AS validated_id
        FROM chosen JOIN lp_quote_cost_run_version v ON v.id=chosen.source_id
          AND v.business_unit_type=:unit AND v.pricing_month=chosen.origin_month
          AND (v.reprice_no IS NULL OR v.reprice_no='') AND v.oa_form_item_id=chosen.item
          AND BINARY v.oa_no=BINARY chosen.oa AND BINARY v.product_code=BINARY chosen.product_code
        JOIN oa_form_item i ON i.id=chosen.item AND i.business_unit_type=:unit
        JOIN oa_form f ON f.id=i.oa_form_id AND f.business_unit_type=:unit AND BINARY f.oa_no=BINARY chosen.oa
        WHERE chosen.pos=1 AND (%5$s)
          AND (:oa IS NULL OR BINARY chosen.oa=BINARY :oa)
          AND (:item IS NULL OR chosen.item=:item) AND (:product IS NULL OR BINARY chosen.product_code=BINARY :product)
        ORDER BY BINARY chosen.product_code
        """.formatted(eligibleBatch(), LEGACY_SOURCE, MonthlyFirstQuoteRepository.SAVED,
            COMPLETE,QuoteVisibilityContext.formCondition("f"));
  }

  static String targets(boolean review) {
    String cost = review ? "r.cost_run_version_id"
        : "IF(b.published_revision IS NULL,r.cost_run_version_id,r.published_cost_version_id)";
    String source = review ? "r.source_cost_version_id"
        : "IF(b.published_revision IS NULL,r.source_cost_version_id,r.published_source_cost_version_id)";
    String taskOk = review ? """
        t.status='SUCCESS' AND t.cost_run_version_id=v.id AND r.calc_status='SUCCESS'
        AND r.oa_form_item_id=s.oa_form_item_id AND BINARY r.oa_no=BINARY s.oa_no
        AND (t.request_snapshot_json IS NULL OR (JSON_VALID(t.request_snapshot_json)
          AND (JSON_EXTRACT(t.request_snapshot_json,'$.sourceCostVersionId') IS NULL
            OR BINARY JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.sourceCostVersionId'))=BINARY CAST(s.source_cost_version_id AS CHAR))))
        """ : "1=1";
    return """
        SELECT s.source_cost_version_id AS source_id,b.id AS batch_id,
          CASE WHEN %1$s=s.source_cost_version_id AND %2$s AND %3$s THEN v.id END AS target_id,
          CASE WHEN r.id IS NULL THEN 'NOT_CALCULATED'
               WHEN COALESCE(%1$s,r.source_cost_version_id)<>s.source_cost_version_id THEN 'SOURCE_MISMATCH'
               WHEN %1$s=s.source_cost_version_id AND v.id IS NOT NULL AND %2$s AND %3$s THEN
                 CASE WHEN b.confirmed_at IS NOT NULL AND
                   (b.published_revision IS NULL OR v.id=r.published_cost_version_id)
                   THEN 'PUBLISHED' ELSE 'PREVIEW' END
               WHEN %4$s IS NULL AND r.calc_status='SUCCESS' THEN 'UNPUBLISHED'
               WHEN %4$s IS NOT NULL AND (%5$s=0 OR t.status='SUCCESS') THEN 'DATA_ISSUE'
               ELSE 'NOT_CALCULATED' END AS target_state
        FROM lp_monthly_reprice_batch b JOIN lp_monthly_reprice_source s ON s.batch_id=b.id
        JOIN lp_quote_cost_run_version original ON original.id=s.source_cost_version_id
          AND original.oa_form_item_id=s.oa_form_item_id AND BINARY original.oa_no=BINARY s.oa_no
          AND original.business_unit_type=b.business_unit_type
        LEFT JOIN lp_monthly_reprice_result r ON r.id=s.object_id AND r.reuse_batch_id=b.id
          AND BINARY r.reprice_no=BINARY b.reprice_no AND r.business_unit_type=b.business_unit_type
          AND r.pricing_month=b.pricing_month AND BINARY r.product_code=BINARY original.product_code
        LEFT JOIN lp_cost_run_task t ON t.batch_no=b.reprice_no AND BINARY t.source_no=BINARY b.reprice_no
          AND BINARY t.calc_object_key=BINARY r.calc_object_key AND t.scene='MONTHLY_REPRICE'
          AND t.business_unit_type=b.business_unit_type AND t.pricing_month=b.pricing_month
          AND t.oa_form_item_id=s.oa_form_item_id AND BINARY t.oa_no=BINARY s.oa_no
          AND BINARY t.product_code=BINARY original.product_code
        LEFT JOIN lp_quote_cost_run_version v ON v.id=(%4$s) AND v.oa_form_item_id=s.oa_form_item_id
          AND BINARY v.oa_no=BINARY s.oa_no AND BINARY v.product_code=BINARY original.product_code
          AND v.business_unit_type=b.business_unit_type AND v.pricing_month=b.pricing_month
          AND BINARY v.reprice_no=BINARY b.reprice_no
        WHERE s.source_cost_version_id IN (:ids) AND b.scope_version=1 AND %6$s
        UNION ALL
        SELECT orig.id AS source_id,b.id,
          CASE WHEN %3$s AND t.status='SUCCESS' THEN v.id END,
          CASE WHEN %3$s AND t.status='SUCCESS' THEN IF(b.status='CONFIRMED','PUBLISHED','PREVIEW')
               ELSE 'NOT_CALCULATED' END
        FROM lp_monthly_reprice_batch b JOIN lp_cost_run_task t ON t.source_no=b.reprice_no
          AND BINARY t.source_no=BINARY b.reprice_no AND t.scene='MONTHLY_REPRICE'
          AND t.business_unit_type=b.business_unit_type AND t.pricing_month=b.pricing_month
        JOIN lp_quote_cost_run_version orig ON orig.id IN (:ids) AND BINARY %7$s=BINARY CAST(orig.id AS CHAR)
          AND orig.business_unit_type=b.business_unit_type AND orig.oa_form_item_id=t.oa_form_item_id
          AND BINARY orig.oa_no=BINARY t.oa_no AND BINARY orig.product_code=BINARY t.product_code
        LEFT JOIN lp_quote_cost_run_version v ON v.id=t.cost_run_version_id AND v.oa_form_item_id=t.oa_form_item_id
          AND v.business_unit_type=b.business_unit_type AND v.pricing_month=b.pricing_month
          AND BINARY v.oa_no=BINARY t.oa_no AND BINARY v.product_code=BINARY t.product_code
          AND BINARY v.reprice_no=BINARY b.reprice_no
        WHERE b.scope_version IS NULL AND %6$s
        ORDER BY batch_id DESC,target_id DESC
        """.formatted(source,taskOk,COMPLETE,cost,review ? "1":"0",eligibleBatch(),LEGACY_SOURCE);
  }
}
