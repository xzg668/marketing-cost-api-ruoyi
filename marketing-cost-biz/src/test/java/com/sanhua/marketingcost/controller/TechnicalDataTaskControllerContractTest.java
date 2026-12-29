package com.sanhua.marketingcost.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishRequest;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActor;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataDocumentSubmissionService.Request;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskApplicationService;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;

class TechnicalDataTaskControllerContractTest {
  @Test
  void exposesTaskLifecycleV2EndpointsWithNewPermissions() throws Exception {
    RequestMapping root = TechnicalDataTaskController.class.getAnnotation(RequestMapping.class);
    assertThat(root.value()).containsExactly("/api/v2/technical-data");

    Method receipt = TechnicalDataTaskController.class.getMethod("dispatchReceipt", String.class);
    assertThat(receipt.getAnnotation(GetMapping.class).value()).containsExactly("/tasks/publish-from-quote/result");
    Method publish = TechnicalDataTaskController.class.getMethod(
        "publishFromQuote", TechnicalDataTaskPublishRequest.class);
    assertThat(receipt.getAnnotation(PreAuthorize.class).value())
        .isEqualTo(publish.getAnnotation(PreAuthorize.class).value());
    assertThat(publish.getAnnotation(PostMapping.class).value())
        .containsExactly("/tasks/publish-from-quote");
    assertThat(publish.getAnnotation(PreAuthorize.class).value())
        .contains("ingest:quote:cost-run:execute")
        .doesNotContain("collaboration:");

    Method workbench = TechnicalDataTaskController.class.getMethod(
        "workbench", int.class, int.class, String.class, String.class, String.class, String.class, Long.class,
        boolean.class, String.class);
    assertThat(workbench.getAnnotation(GetMapping.class).value())
        .containsExactly("/products");
    assertThat(workbench.getAnnotation(PreAuthorize.class).value())
        .contains("technical:data:task:list", "technical:data:admin:operate");

    Method detail = TechnicalDataTaskController.class.getMethod("detail", Long.class);
    assertThat(detail.getAnnotation(GetMapping.class).value())
        .containsExactly("/tasks/{taskId}");

    Method validate = TechnicalDataTaskController.class.getMethod("validate", Long.class);
    assertThat(validate.getAnnotation(PostMapping.class).value())
        .containsExactly("/tasks/{taskId}/validate");
    assertThat(validate.getAnnotation(PreAuthorize.class).value())
        .contains("technical:data:task:edit")
        .doesNotContain("collaboration:");

    Method submit = TechnicalDataTaskController.class.getMethod(
        "submitDocument", long.class, Request.class);
    assertThat(submit.getAnnotation(PostMapping.class).value())
        .containsExactly("/forms/{formId}/submit");
    assertThat(submit.getAnnotation(PreAuthorize.class).value())
        .contains("technical:data:task:edit")
        .doesNotContain("collaboration:");
  }

  @Test
  void batchPublishAcceptsProductIdsAndCapturesUntrustedSourceFields() throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var request = mapper.readValue("""
        {"requestId":"batch-1","oaFormItemIds":[10,11],"accountingMonth":"2026-09",
         "assigneeUserId":101,"validPackageSource":true,"oaNo":"forged"}
        """, TechnicalDataTaskPublishRequest.class);
    assertThat(request.getOaFormItemIds()).containsExactly(10L, 11L);
    assertThat(request.getAssigneeUserId()).isEqualTo(101L);
    assertThat(request.getUnknownFields()).containsKeys("validPackageSource", "oaNo");
  }

  @Test
  void onlyTheOldCostingHeaderMayOpenTheOrderFromAnItemFilter() throws Exception {
    var actor = new TechnicalDataActor(
        7L, "核算员", Set.of("ingest:quote:cost-run:execute"));
    var service = Mockito.mock(
        TechnicalDataTaskApplicationService.class);
    var mvc = MockMvcBuilders.standaloneSetup(
        new TechnicalDataTaskController(service, null, null, () -> actor, null, null)).build();
    var link = "http://localhost/collaboration/tasks?oaNo=OA-7&oaFormItemId=981&accountingMonth=2026-12";
    var url = "/api/v2/technical-data/products?current=1&size=20&accountingMonth=2026-12&oaNo=OA-7&oaFormItemId=981";
    for (String ref : List.of("", "broken %url", link + "&focusModule=PRICE", link + "&sourceNodeId=8",
        link + "&productFeeCode=TOOL", link + "&supplement=7", link + "&submission=5", link + "&oaFormItemId=981",
        link.replace("OA-7", "OA-8"), link.replace("981", "982"), link.replace("2026-12", "2026-11"),
        link.replace("/collaboration/tasks", "/collaboration/technical-data/forms/99"))) {
      mvc.perform(MockMvcRequestBuilders.get(url).header("Referer", ref))
          .andExpect(MockMvcResultMatchers.status().isOk());
      Mockito.verify(service).workbench(1, 20, null, "2026-12", null, "OA-7", 981L, actor);
      Mockito.clearInvocations(service);
    }
    mvc.perform(MockMvcRequestBuilders.get(url).header("Referer", link))
        .andExpect(MockMvcResultMatchers.status().isOk());
    Mockito.verify(service).workbenchFromCosting(1, 20, null, "2026-12", null, "OA-7", 981L, actor);
    Mockito.clearInvocations(service);
    mvc.perform(MockMvcRequestBuilders.get(url).param("fromCosting", "true"))
        .andExpect(MockMvcResultMatchers.status().isOk());
    Mockito.verify(service).workbenchFromCosting(1, 20, null, "2026-12", null, "OA-7", 981L, actor);
  }

  @Test
  void contractDoesNotExposeLegacyCollaborationNamespace() {
    RequestMapping root = TechnicalDataTaskController.class.getAnnotation(RequestMapping.class);
    assertThat(root.value()).allMatch(path -> !path.contains("collaboration"));
    assertThat(Arrays.stream(TechnicalDataTaskController.class.getDeclaredMethods())
        .flatMap(method -> Arrays.stream(method.getAnnotations()))
        .map(Object::toString))
        .noneMatch(annotation -> annotation.contains("collaboration:"));
  }
}
