package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingScrap;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.service.MakePartNoScrapConfirmationService;
import com.sanhua.marketingcost.service.MakePartScrapMappingService;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 只把本轮已生效的明确选择补入回收表。草稿、提交回执、自动匹配及原有多选均不发布。 */
@Service
@RequiredArgsConstructor
public class TechnicalScrapPublication {
  private final JdbcTemplate jdbc;
  private final TechnicalModuleAcceptance acceptance;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataParticipantVersions versions;
  private final TechnicalDataVersionContentCodec codec;
  private final MakePartScrapMappingService mappings;
  private final MakePartNoScrapConfirmationService noScrap;

  private record Submission(long task, long product, long module, long version, String type) {}
  private record Key(String unit, String month, String material) {}
  private record Choice(QuoteTechTask task, String code, String name, String spec, String unit, ManufacturingScrap scrap) {
    Key key() { return new Key(task.getBusinessUnitType(), task.getAccountingMonth(), code); }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void approved(long formId) {
    var submissions = jdbc.query("""
        SELECT t.id,p.id,m.id,m.current_version_id,m.module_type
        FROM lp_quote_tech_task t
        JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
        JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.required_flag=1
        JOIN lp_quote_tech_data_version v ON v.id=m.current_version_id AND v.product_id=p.id
        WHERE t.oa_form_id=? AND t.active_flag=1 AND t.oa_flow_id IS NOT NULL
          AND m.module_status IN ('SUBMITTED','APPROVED') AND p.effective_version_id IS NOT NULL
          AND ((m.module_type='DRAWING_BOM' AND JSON_CONTAINS_PATH(v.technical_bom_json,'one',
                '$.nodes[*].scrapChoice','$.nodes[*].rawMaterial.evidence.scrapMappings[*].entryMode'))
            OR (m.module_type='MANUFACTURING' AND JSON_CONTAINS_PATH(v.manufacturing_json,'one',
                '$.items[*].evidence.scrapMappings[*].entryMode')))
        ORDER BY t.id,p.id,m.id
        """, (r, i) -> new Submission(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getString(5)), formId);
    var choices = new ArrayList<Choice>();
    for (var row : submissions) {
      var task = repository.findTask(row.task()).orElseThrow();
      if (acceptance.accepted(task, row.module(), row.version()))
        collect(choices, task, versions.verified(row.version(), row.product()), row.type());
    }
    publish(choices);
  }

  void confirmDirect(QuoteTechTask task, QuoteTechDataVersion version, List<QuoteTechModule> modules) {
    var choices = new ArrayList<Choice>();
    for (var module : modules) collect(choices, task, version, module.getModuleType());
    publish(choices);
  }

  private void collect(List<Choice> choices, QuoteTechTask task, QuoteTechDataVersion version, String module) {
    if ("MANUFACTURING".equals(module)) {
      var manufacturing = codec.manufacturing(version);
      if (manufacturing != null) manufacturing.items().forEach(raw -> collect(choices, task, raw));
    }
    if (!"DRAWING_BOM".equals(module)) return;
    var bom = codec.technicalBom(version);
    if (bom == null) return;
    for (var parent : bom.nodes()) {
      if (parent.rawMaterial() != null) collect(choices, task, parent.rawMaterial());
      var choice = parent.scrapChoice();
      if (choice == null || choice.noScrap()) continue;
      var raw = bom.nodes().stream().filter(n -> parent.input().hierarchy().equals(TechnicalBomRows.parent(n.input().hierarchy()))
          && choice.rawMaterialNo().equals(n.resolvedMaterialCode())).findFirst().orElseThrow();
      choices.add(new Choice(task, choice.rawMaterialNo(), raw.input().name(), raw.input().specification(),
          raw.purchasingUnit(), choice.scrap()));
    }
  }

  private void collect(List<Choice> choices, QuoteTechTask task, RawMaterial raw) {
    var evidence = raw.evidence();
    if (evidence == null || !evidence.manualScrap() || evidence.scrapMappings().size() != 1) return;
    var scrap = evidence.scrapMappings().getFirst();
    if ("SELECTED".equals(scrap.entryMode()) || "MANUAL".equals(scrap.entryMode()))
      choices.add(new Choice(task, raw.rawMaterialNo(), evidence.rawMaterialName(), evidence.rawMaterialSpec(), raw.unit(), scrap));
  }

  private void publish(List<Choice> choices) {
    // 同一批审批有不同意见时保留各单的选择，不把其中任意一项推广为公共关系。
    var groups = choices.stream().collect(Collectors.groupingBy(Choice::key));
    for (var group : groups.values()) {
      var first = group.getFirst();
      if (group.stream().allMatch(c -> c.scrap().materialNo().equals(first.scrap().materialNo()))) insertMissing(first);
    }
  }

  private void insertMissing(Choice row) {
    var key = row.key();
    jdbc.queryForList("""
        SELECT id FROM lp_material_scrap_effective_ref WHERE business_unit_type=? AND material_code=?
        ORDER BY origin,effective_month,source_slot FOR UPDATE
        """, Long.class, key.unit(), key.material());
    if (!mappings.listMappings(key.material(), key.unit(), key.month()).isEmpty()) return;
    var confirmation = noScrap.findEffective(key.material(), key.month(), key.unit());
    if (confirmation != null && "ACTIVE".equals(confirmation.getStatus())) return;
    jdbc.update("""
        INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,business_unit_type,
          material_code,material_name,material_spec,material_unit,scrap_code,scrap_name,scrap_unit,
          ratio,source_type,source_doc_no,confirmed_by,confirmed_item_id)
        VALUES(?,'CONFIRMED',?,?,?,?,?,?,?,?,1,'TECHNICAL',?,?,?)
        ON DUPLICATE KEY UPDATE id=id
        """, key.month(), key.unit(), key.material(), row.name(), row.spec(), row.unit(),
        row.scrap().materialNo(), row.scrap().name(), row.scrap().unit(),
        row.task().getTaskNo(), row.task().getAssigneeName(), row.task().getOaFormItemId());
  }
}
