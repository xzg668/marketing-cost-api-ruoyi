package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TechnicalMakePartCorrectionTest {
  private final TechnicalDataActor technician = new TechnicalDataActor(7L, "技术员", Set.of("technical:data:task:edit"));
  private final TechnicalDataActor admin = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin"), null, "admin");
  private final QuoteTechTask task = new QuoteTechTask();
  private final QuoteTechModule make = new QuoteTechModule();
  private final QuoteTechModule packaging = new QuoteTechModule();
  private final Recipient owner = recipient(7L, "OPEN", null, List.of("PACKAGE"));

  private static Recipient recipient(long user, String state, Long submission, List<String> types) {
    return new Recipient(user, 9, 2, user, "技术员", null, "ASSIGN", types, 1, "本轮",
        "CONFIRMED", state, null, null, null, null, submission, 1, 1, null, true, null, null, null,
        submission == null ? null : types);
  }

  TechnicalMakePartCorrectionTest() {
    task.setId(9L); task.setOaFormId(81L); task.setActiveFlag(1); task.setAssigneeUserId(7L);
    task.setTaskStatus("IN_PROGRESS"); task.setExternalTaskStatus("PUBLISHED"); task.setOaAssignmentVersion(2);
    make.setModuleType("MANUFACTURING"); make.setRequiredFlag(0); make.setModuleStatus("NOT_REQUIRED");
    make.setRequirementReasonCode("MANUFACTURING_SOURCE_AVAILABLE");
    packaging.setModuleType("PACKAGE"); packaging.setRequiredFlag(1); packaging.setModuleStatus("READY");
    packaging.setAssigneeUserId(7L);
  }

  private TechnicalMakePartCorrection correction(TechnicalDataActor actor, Recipient... people) {
    return TechnicalMakePartCorrection.forTask(task, List.of(make, packaging), List.of(people), actor);
  }

  @Test void openAndReturnedUseTheSameProductOwnerIncludingAnAdminEditingTheirDraft() {
    assertThat(correction(technician, owner).ownerId()).isEqualTo(7L);
    task.setTaskStatus("PARTIALLY_RETURNED"); packaging.setModuleStatus("RETURNED");
    var returned = recipient(7L, "OPEN", 42L, List.of("PACKAGE"));
    assertThat(correction(technician, returned).recipient()).isSameAs(returned);
    assertThat(correction(admin, returned).ownerId()).isEqualTo(7L);
    assertThat(make.getRequiredFlag()).isZero();
    assertThat(make.getCurrentVersionId()).isNull();
  }

  @Test void onlyAnOpenJobWithThisGallerySourceCanStartACorrection() {
    assertThat(correction(new TechnicalDataActor(8L, "另一人", technician.authorities()), owner)).isNull();
    assertThat(correction(new TechnicalDataActor(7L, "报价员", Set.of("ROLE_bu_staff","technical:data:task:edit")), owner)).isNull();
    for (String state : List.of("WAITING","RETURN_PENDING","SUBMITTED","DONE","CANCELLED")) {
      assertThat(correction(technician, recipient(7L, state, null, List.of("PACKAGE")))).as(state).isNull();
    }
    for (String reason : List.of("MANUFACTURING_U9_SOURCE","TECH_BOM_RELATIONS_AVAILABLE","MANUFACTURING_RAW_MISSING","MANUFACTURING_QUERY_FAILED")) {
      make.setRequirementReasonCode(reason);
      assertThat(correction(technician, owner)).as(reason).isNull();
    }
    make.setRequirementReasonCode("MANUFACTURING_SOURCE_AVAILABLE");
    make.setOaEditAllowed(0);
    assertThat(correction(technician, owner)).isNull();
    make.setOaEditAllowed(1); task.setTaskStatus("APPROVED");
    assertThat(correction(admin, owner)).isNull();
  }

  @Test void splitResponsibilitiesUseTheBomOwnerAndNeverGuessFromTheLoggedInAccount() {
    var other = recipient(8L, "OPEN", null, List.of("SALARY"));
    assertThat(correction(technician, owner, other)).isNull();
    var bomOwner = recipient(7L, "OPEN", null, List.of("DRAWING_BOM"));
    assertThat(correction(technician, bomOwner, other).ownerId()).isEqualTo(7L);
    assertThat(correction(admin, bomOwner, recipient(8L, "OPEN", null, List.of("DRAWING_BOM")))).isNull();
  }
}
