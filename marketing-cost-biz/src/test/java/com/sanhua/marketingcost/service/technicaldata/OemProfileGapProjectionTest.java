package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.ingest.QuoteCostingWorkspaceResponse;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import org.junit.jupiter.api.Test;

class OemProfileGapProjectionTest {
  private static final String PROFILE = "请补录产品属性对照表";
  private static final String REST = "本成品没有生效的直接人工工资，请补录并送审；未取到净损失率，无法计算成本。";
  private static final String VERIFIED = """
      {"pending":{"check":{"oaFormItemId":3,"accountingMonth":"2026-12","fingerprint":"same",
        "modules":[{"moduleType":"PROFILE","required":false,"availability":"AVAILABLE",
          "sourceReference":"OEM_DEFAULT:标准品"}]}}}
      """;

  private QuoteCostingWorkspaceResponse project(String json, String reason, int gaps) {
    return project(json, reason, gaps, true);
  }

  private QuoteCostingWorkspaceResponse project(String json, String reason, int gaps, boolean oem) {
    var saved = new QuoteCostingWorkspace();
    saved.setOaFormItemId(3L);
    saved.setTechnicalCheckJson(json);
    saved.setTechnicalCheckFingerprint("same");
    var view = new QuoteCostingWorkspaceResponse();
    view.setPeriodMonth("2026-12");
    view.setWorkspaceStatus("WAIT_TECH_DATA");
    view.setLastErrorCode("TECH_DATA_EFFECTIVE_VERSION_MISSING");
    view.setLastErrorMessage(reason);
    view.setGapCount(gaps);
    QuoteCostingWorkspaceResponse.projectResolvedProfile(saved, view, oem);
    assertThat(saved.getTechnicalCheckJson()).isEqualTo(json);
    return view;
  }

  @Test void keepsSalaryAndLossUntilTheyAreResolved() {
    var row = project(VERIFIED, PROFILE + "；" + REST, 3);
    assertThat(row.getLastErrorMessage()).isEqualTo(REST);
    assertThat(row.getGapCount()).isEqualTo(2);
    assertThat(row.getWorkspaceStatus()).isEqualTo("WAIT_TECH_DATA");
  }

  @Test void resolvedProfileAloneDoesNotCreateASuccessfulCost() {
    var row = project(VERIFIED, PROFILE, 1);
    assertThat(row.getGapCount()).isZero();
    assertThat(row.getLastErrorMessage()).isNull();
    assertThat(row.getWorkspaceStatus()).isEqualTo("STALE");
    assertThat(row.getInputChanged()).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"PRODUCT_PROPERTY:8327:定制品", "PRODUCT_PROPERTY_MODEL:XTF15H03:8327:定制品"})
  void verifiedCustomPropertyClearsOnlyItsOriginalGap(String source) {
    String checked = VERIFIED.replace("OEM_DEFAULT:标准品", source)
        .replace("\"required\":false", "\"reasonCode\":\"PRODUCT_PROPERTY_AVAILABLE\",\"required\":false")
        .replace("\"pending\":", """
            "check":{"modules":[{"moduleType":"PROFILE","required":true,
              "reasonCode":"PRODUCT_PROPERTY_MISSING","reason":"请补录产品属性对照表"}]},"pending":
            """);
    var row = project(checked, PROFILE + "；" + REST, 3, false);
    assertThat(row.getGapCount()).isEqualTo(2);
    assertThat(row.getLastErrorMessage()).isEqualTo(REST);
    assertThat(project(checked, PROFILE, 1, false).getWorkspaceStatus()).isEqualTo("STALE");
    assertThat(project(checked, PROFILE, 1, true).getWorkspaceStatus()).isEqualTo("WAIT_TECH_DATA");
    for (String other : java.util.List.of(checked.replace("PRODUCT_PROPERTY_MISSING", "JJB_PRODUCT_FEES_REQUESTED"),
        checked.replace("定制品", "OEM"), checked.replace("same", "later"), checked.replace("2026-12", "2026-11"),
        checked.replace("AVAILABLE", "ERROR"), checked.replace("\"check\":{\"oaFormItemId\"", "\"dirty\":\"retry\",\"check\":{\"oaFormItemId\""))) {
      assertThat(other).isNotEqualTo(checked);
      assertThat(project(other, PROFILE, 1, false).getLastErrorMessage()).isEqualTo(PROFILE);
    }
  }

  @Test void verifiedOemClearsOnlyTheSpecificConflictFromItsOwnOriginalCheck() {
    String conflict = "U9 料品档案中型号 A 的产品属性不一致，请核实标准品或非标品分类";
    String saved = VERIFIED.replace("\"pending\":", """
        "check":{"modules":[{"moduleType":"PROFILE","required":true,
          "reasonCode":"PRODUCT_PROPERTY_MISSING","reason":"%s"}]},"pending":
        """.formatted(conflict));
    var row = project(saved, conflict + "；" + REST, 3);
    assertThat(row.getGapCount()).isEqualTo(2);
    assertThat(row.getLastErrorMessage()).isEqualTo(REST);
    assertThat(project(saved, "其他冲突", 1).getLastErrorMessage()).isEqualTo("其他冲突");
  }

  @Test void mismatchedIncompleteAndConflictingChecksCannotClearAGap() {
    for (String json : java.util.List.of(VERIFIED.replace(":3,", ":4,"), VERIFIED.replace("2026-12", "2026-11"),
        VERIFIED.replace("same", "new"), VERIFIED.replace("AVAILABLE", "MISSING"),
        VERIFIED.replace("false", "true"), VERIFIED.replace("OEM_DEFAULT", "PRODUCT_PROPERTY"),
        VERIFIED.replace("\"check\":", "\"dirty\":\"next\",\"check\":"), "{", "{}")) {
      assertThat(project(json, PROFILE, 1).getLastErrorMessage()).isEqualTo(PROFILE);
    }
    String conflict = "型号 A 对应多条产品属性且系数不一致，" + PROFILE;
    assertThat(project(VERIFIED, conflict, 1).getLastErrorMessage()).isEqualTo(conflict);
  }
}
