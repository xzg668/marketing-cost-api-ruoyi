package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareCalculationResult;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.service.PricePrepareService;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Problem;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Module;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.time.LocalDateTime;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TechnicalDataPreviewServiceTest {
  final TechnicalDataPreviewContext contexts=mock(TechnicalDataPreviewContext.class);
  final TechnicalDataPublicSourceCheck sources=mock(TechnicalDataPublicSourceCheck.class);
  final TechnicalDataSharedModuleQuery shared=mock(TechnicalDataSharedModuleQuery.class);
  final TechnicalDataActor actor=new TechnicalDataActor(101L,"技术",Set.of("technical:data:task:edit"));
  final QuoteTechnicalDataRepository repository=mock(QuoteTechnicalDataRepository.class);
  final OaMessageCodec codec=new OaMessageCodec(new ObjectMapper().findAndRegisterModules());
  final TechnicalDataInputPreviewService inputs=new TechnicalDataInputPreviewService(repository,
      mock(TechnicalDataSharedModules.class),null,null,null,null,null,null,
      new TechnicalDataNetLossApplicationService(null,null,null,null,null,codec,null,null,null),codec);
  final TechnicalDataSavedInputPreviewService saved=mock(TechnicalDataSavedInputPreviewService.class);
  final TechnicalDataBomPreviewService boms=mock(TechnicalDataBomPreviewService.class);
  final TechnicalDataPricePreviewService prices=mock(TechnicalDataPricePreviewService.class);
  final TechnicalDataPreviewService service=new TechnicalDataPreviewService(contexts,sources,shared,
      new OaMessageCodec(new ObjectMapper().findAndRegisterModules()),inputs,saved,boms,prices);
  final LocalDateTime now=LocalDateTime.of(2026,11,26,10,0);
  TechnicalDataPreviewServiceTest() {
    var context=new QuoteBomReadContext(1L,10L,"OA", "2026-11","COMMERCIAL","P","产品",null,"M","210","COMMERCIAL",now.toLocalDate(),now);
    when(contexts.read(any(),any(),any())).thenReturn(new TechnicalDataPreviewContext.Context(
        new TechnicalBomContextQuery.Target(context,new TechnicalBomRows.Product("P","产品","M",null)),
        new Identity(10L,1L,"2026-11","COMMERCIAL","210","COMMERCIAL","P",20L,3,101L),
        Set.of(TechnicalDataModuleType.NET_LOSS,TechnicalDataModuleType.DRAWING_BOM),List.of()));
    when(shared.describe(any(),any(),any())).thenReturn(List.of());
    when(saved.inspect(any(),any(),any())).thenReturn(List.of());
    when(sources.previewDataSources(any(),any())).thenAnswer(call->{
      Set<TechnicalDataModuleType> selected=call.getArgument(1);
      return sources.previewDataSources(call.getArgument(0)).stream().filter(f->selected.contains(f.moduleType())).toList();
    });
    var product=new com.sanhua.marketingcost.entity.QuoteTechProduct();product.setId(20L);product.setTaskId(30L);product.setOaFormItemId(10L);product.setMaterialNo("P");
    when(repository.findProduct(20L)).thenReturn(java.util.Optional.of(product));
    when(repository.findTask(30L)).thenReturn(java.util.Optional.of(new com.sanhua.marketingcost.entity.QuoteTechTask()));
  }
  TechnicalDataSourceFact fact(TechnicalDataModuleType type,TechnicalDataAvailability state,String reference) {
    return new TechnicalDataSourceFact(type,state,"SOURCE_"+state,"明确原因",reference,now);
  }
  TechnicalDataPreviewRequest request(String expected,String percent) {
    var net=new TechnicalDataNetLossSaveRequest();net.setEntryMode("MANUAL");net.setPercent(percent);
    return new TechnicalDataPreviewRequest("2026-11","COMMERCIAL","210",20L,3,expected,
        percent==null ? null : new TechnicalDataPreviewRequest.Inputs(null,null,null,null,null,null,null,net,null));
  }
  @Test void preservesMissingWaitingErrorsAvailableAndUncheckedSeparately() {
    when(sources.previewDataSources(any())).thenReturn(List.of(
        fact(TechnicalDataModuleType.PROFILE,TechnicalDataAvailability.MISSING,"P"),
        fact(TechnicalDataModuleType.MANUFACTURING,TechnicalDataAvailability.UNCONFIRMED,"M"),
        fact(TechnicalDataModuleType.SALARY,TechnicalDataAvailability.ERROR,"S"),
        fact(TechnicalDataModuleType.NET_LOSS,TechnicalDataAvailability.AVAILABLE,"N")));
    var result=service.preview(10L,request(null,null),actor);
    assertThat(result.modules()).hasSize(9);
    assertThat(result.modules()).extracting(Module::state).contains(State.MISSING,State.WAITING,State.ERROR,State.AVAILABLE,State.NOT_CHECKED);
    assertThat(result.financialReadiness()).isEqualTo(Readiness.UNCONFIRMED);
    assertThat(result.technicalReadiness()).isEqualTo(Readiness.INCOMPLETE);
  }
  @Test void assignedNetLossStillChecksSavedEvidenceWhenPublicRateAppears() {
    var type = TechnicalDataModuleType.NET_LOSS;
    when(sources.previewDataSources(any())).thenReturn(List.of(fact(type, TechnicalDataAvailability.AVAILABLE, "RATE2")));
    var outdated = new Module(type, State.MISSING, "SAVED_INPUT_INVALID", "请核对新的公共费率", "RATE1", true);
    when(saved.inspect(any(), any(), any())).thenAnswer(call -> {
      Set<TechnicalDataModuleType> selected = call.getArgument(2);
      return selected.contains(type) ? List.of(outdated) : List.of();
    });
    var result = service.preview(10L, request(null, null), actor);
    assertThat(result.modules()).filteredOn(m -> m.type() == type).singleElement().satisfies(module -> {
      assertThat(module.state()).isEqualTo(State.MISSING);
      assertThat(module.reasonCode()).isEqualTo("SAVED_INPUT_INVALID");
      assertThat(module.message()).isEqualTo(outdated.message());
      assertThat(module.editable()).isTrue();
      assertThat(module.inputRevision()).isNotBlank();
    });
    assertThat(result.technicalReadiness()).isEqualTo(Readiness.INCOMPLETE);
  }

  @Test void currentManualRateUsesOriginalPrecisionAndDoesNotApproveFinancialPricing() {
    when(sources.previewDataSources(any())).thenReturn(List.of(fact(TechnicalDataModuleType.NET_LOSS,TechnicalDataAvailability.MISSING,"N")));
    var result=service.preview(10L,request(null,"0.475"),actor);
    assertThat(result.modules().get(7).state()).isEqualTo(State.INPUT_COMPLETE);
    assertThat(result.technicalReadiness()).isEqualTo(Readiness.UNCONFIRMED);
    assertThat(result.financialReadiness()).isEqualTo(Readiness.UNCONFIRMED);
    var negative=service.preview(10L,request(null,"-1"),actor);
    assertThat(negative.modules().get(7).state()).isEqualTo(State.MISSING);
    assertThat(negative.technicalReadiness()).isEqualTo(Readiness.INCOMPLETE);
    var prepared=inputs.inspect(contexts.read(10L,request(null,"0.475"),actor),request(null,"0.475"),actor);
    assertThat(prepared.netLoss().content().rate()).isEqualByComparingTo("0.00475");
  }
  @Test void repeatedInputsAreStableButSourceOrInputChangesInvalidateRevision() {
    when(sources.previewDataSources(any())).thenReturn(List.of(fact(TechnicalDataModuleType.NET_LOSS,TechnicalDataAvailability.MISSING,"N1")));
    var first=service.preview(10L,request(null,"0.475"),actor);
    var same=service.preview(10L,request(first.sourceRevision(),"0.475"),actor);
    assertThat(same.checkRevision()).isEqualTo(first.checkRevision());
    var changed=service.preview(10L,request(null,"0.476"),actor);
    assertThat(changed.inputRevision()).isNotEqualTo(first.inputRevision());
    assertThat(changed.sourceRevision()).isEqualTo(first.sourceRevision());
    when(sources.previewDataSources(any())).thenReturn(List.of(fact(TechnicalDataModuleType.NET_LOSS,TechnicalDataAvailability.AVAILABLE,"N2")));
    assertThatThrownBy(()->service.preview(10L,request(first.sourceRevision(),null),actor))
        .isInstanceOfSatisfying(TechnicalDataTaskException.class,e->assertThat(e.code()).isEqualTo(TechnicalDataTaskErrorCode.VERSION_CONFLICT));
  }
  @Test void validLocalInputCannotHideSourceFailure() {
    when(sources.previewDataSources(any())).thenReturn(List.of(fact(TechnicalDataModuleType.NET_LOSS,TechnicalDataAvailability.ERROR,"failed")));
    assertThat(service.preview(10L,request(null,"0.475"),actor).modules().get(7).state()).isEqualTo(State.ERROR);
  }
  @Test void aSourceExceptionProducesExplicitErrorsInsteadOfAnEmptySuccessfulResult() {
    when(sources.previewDataSources(any())).thenThrow(new IllegalStateException("database failure"));
    var result=service.preview(10L,request(null,null),actor);
    assertThat(result.modules()).hasSize(9);
    assertThat(result.modules()).filteredOn(m->m.type()!=TechnicalDataModuleType.PRICE).allMatch(m->m.state()==State.ERROR);
    assertThat(result.technicalReadiness()).isEqualTo(Readiness.UNCONFIRMED);
  }
  @Test void invalidBomQuantityIsRejectedBeforeSourceInspection() {
    var row=new TechnicalBomRows.Row(2,"1","C","子件","M","",new BigDecimal("-1"),"只","采购件","",null,"");
    var request=new TechnicalDataPreviewRequest("2026-11",null,null,20L,3,null,
        new TechnicalDataPreviewRequest.Inputs(null,List.of(row),null,null,null,null,null,null,null));
    assertThatThrownBy(()->service.preview(10L,request,actor)).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(sources);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"UPLOAD", "REFERENCE"})
  void packageUploadChecksItsOwnPricesWhileOtherBomMaterialsArePending(String source) {
    var prepare = mock(PricePrepareService.class);
    var tasks = mock(TechnicalDataTaskRepository.class);
    var reads = mock(TechnicalDataReadPolicy.class);
    when(reads.version(any(), any(), any(), isNull())).thenReturn(null);
    var inspection = new TechnicalDataPricePreviewService(contexts, boms, prepare, codec, repository,
        tasks, reads, mock(TechnicalDataVersionContentCodec.class), null,
        mock(TechnicalDataPricePublication.class), inputs, mock(TechnicalDataPriceRequirements.class));
    var original = contexts.read(10L, request(null, null), actor);
    var scope = new TechnicalDataPreviewContext.Context(original.target(), original.identity(),
        Set.of(TechnicalDataModuleType.PACKAGE), List.of());
    var drawing = new com.sanhua.marketingcost.entity.QuoteTechModule();
    drawing.setModuleType("DRAWING_BOM");
    drawing.setReferenceSourceType("TECH_" + source);
    drawing.setModuleStatus("READY");
    drawing.setCurrentVersionId(11L);
    var price = new com.sanhua.marketingcost.entity.QuoteTechModule();
    price.setModuleType("PRICE");
    when(tasks.findModules(20L)).thenReturn(List.of(drawing, price));
    var bom = new TechnicalDataBomPreviewService.Result(scope.identity(), State.AVAILABLE, source, "BOM-A",
        null, List.of(), List.of(), List.of(), new TechnicalBomCalculationInput(null, null, null, Map.of(), null));
    var waiting = inspection.preview(scope, request(null, null), actor, bom);
    assertThat(waiting.demands()).isEmpty();
    verifyNoInteractions(prepare);

    var material = new QuotationPriceSession.Input("MAT", "210", "克", null, null, null, null,
        BigDecimal.ONE, QuotationPriceSession.Purpose.MATERIAL);
    var box = new QuotationPriceSession.Input("BOX", "210", "件", null, null, null, null,
        BigDecimal.ONE, QuotationPriceSession.Purpose.PACKAGE);
    var missing = new Problem(Failure.MISSING, "缺价");
    var prepared = new PricePrepareCalculationResult();
    prepared.setInspectedInputs(new QuotationPriceSession.Read(Map.of(), Map.of(material, missing, box, missing)));
    when(prepare.calculateInput(bom.calculation())).thenReturn(prepared);
    var packaging = new TechnicalDataPackageSaveRequest();
    packaging.setEntryMode("UPLOAD");
    var request = new TechnicalDataPreviewRequest("2026-11", "COMMERCIAL", "210", 20L, 3, null,
        new TechnicalDataPreviewRequest.Inputs(null, null, null, packaging, null, null, null, null, null));
    var result = inspection.preview(scope, request, actor, bom);
    assertThat(result.demands()).singleElement().satisfies(d -> {
      assertThat(d.input()).isEqualTo(box);
      assertThat(d.requiresEntry()).isTrue();
    });
    assertThat(result.technicalReadiness()).isEqualTo(Readiness.UNCONFIRMED);
    assertThat(result.financialReadiness()).isEqualTo(Readiness.UNCONFIRMED);
    assertThat(result.issues()).isEqualTo(waiting.issues());

    var saved = new com.sanhua.marketingcost.entity.QuoteTechModule();
    saved.setModuleType("PACKAGE");
    saved.setEntryMode("UPLOAD");
    saved.setCurrentVersionId(12L);
    when(tasks.findModules(20L)).thenReturn(List.of(drawing, price, saved));
    var reopened = inspection.preview(scope, request(null, null), actor, bom);
    assertThat(reopened.demands()).isEqualTo(result.demands());
    assertThat(inspection.preview(original, request(null, null), actor, bom).demands()).isEmpty();
    packaging.setEntryMode("MANUAL");
    assertThat(inspection.preview(scope, request, actor, bom).demands()).isEmpty();
  }

  @Test void materialPriceErrorReachesTheCheckResultEvenWhenPreparationHasNoGapRow() {
    var prepare = mock(PricePrepareService.class);
    var inspection = new TechnicalDataPricePreviewService(contexts, boms, prepare, codec, repository,
        null, null, null, null, null, inputs, mock(TechnicalDataPriceRequirements.class));
    var identity = new Identity(10L, 1L, "2026-11", "COMMERCIAL", "210", "COMMERCIAL", "P", null, null, 101L);
    var scope = new TechnicalDataPreviewContext.Context(null, identity, Set.of(), List.of());
    var bom = new TechnicalDataBomPreviewService.Result(identity, State.AVAILABLE, "GALLERY", "BOM-A",
        null, List.of(), List.of(), List.of(), new TechnicalBomCalculationInput(null, null, null, Map.of(), null));
    var material = new QuotationPriceSession.Input("BALL", "210", "克", "S3", null, null, null,
        new BigDecimal("0.1"), QuotationPriceSession.Purpose.MATERIAL);
    var prepared = new PricePrepareCalculationResult();
    prepared.setInspectedInputs(new QuotationPriceSession.Read(Map.of(),
        Map.of(material, new Problem(Failure.INVALID_INPUT, "价格依据不一致"))));
    when(prepare.calculateInput(bom.calculation())).thenReturn(prepared);

    var result = inspection.preview(scope, request(null, null), actor, bom);
    assertThat(result.technicalReadiness()).isEqualTo(Readiness.UNCONFIRMED);
    assertThat(result.issues()).singleElement().asString().contains("BALL", "价格依据不一致");
    assertThat(result.demands()).singleElement().satisfies(d -> {
      assertThat(d.status()).isEqualTo("ERROR");
      assertThat(d.requiresEntry()).isFalse();
    });
  }

  @Test void confirmedSalaryGapSurvivesIndependentPriceException() {
    when(sources.previewDataSources(any())).thenReturn(List.of(fact(TechnicalDataModuleType.SALARY,TechnicalDataAvailability.MISSING,"SALARY")));
    var bom=new TechnicalDataBomPreviewService.Result(null,State.AVAILABLE,"UPLOAD","BOM-A",null,List.of(),List.of(),List.of(),null);
    when(boms.preview(any(),any(),any(),any())).thenReturn(bom);
    when(prices.preview(any(),any(),any(),any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("timeout"));
    var result=service.preview(10L,request(null,null),actor);
    assertThat(result.modules()).filteredOn(m->m.type()==TechnicalDataModuleType.SALARY).singleElement().satisfies(m->assertThat(m.state()).isEqualTo(State.MISSING));
    assertThat(result.modules()).filteredOn(m->m.type()==TechnicalDataModuleType.PRICE).singleElement().satisfies(m->assertThat(m.state()).isEqualTo(State.ERROR));
    assertThat(result.technicalReadiness()).isEqualTo(Readiness.INCOMPLETE);
  }
  @Test void readsPublicSourcesOnceAndReturnsIdenticalRevisionsWhenItMustRetryIndividually() {
    var types = java.util.EnumSet.complementOf(java.util.EnumSet.of(TechnicalDataModuleType.PRICE));
    when(sources.previewDataSources(any())).thenReturn(types.stream()
        .map(type -> fact(type, TechnicalDataAvailability.MISSING, type.name())).toList());
    var grouped = service.preview(10L, request(null, null), actor);
    verify(sources).previewDataSources(any(), eq(types));
    verify(sources, times(1)).previewDataSources(any(), any());
    doThrow(new IllegalStateException("group read failed")).when(sources).previewDataSources(any(), eq(types));
    var retried = service.preview(10L, request(null, null), actor);
    assertThat(retried).isEqualTo(grouped);
  }
  @Test void aFailedPublicModuleDoesNotReplaceKnownFactsInOtherModules() {
    when(sources.previewDataSources(any())).thenReturn(List.of(fact(TechnicalDataModuleType.SALARY,TechnicalDataAvailability.MISSING,"salary")));
    doThrow(new org.springframework.dao.DataAccessResourceFailureException("broken packaging source"))
        .when(sources).previewDataSources(any(),argThat(types -> types.contains(TechnicalDataModuleType.PACKAGE)));
    var result=service.preview(10L,request(null,null),actor);
    assertThat(result.modules()).filteredOn(m->m.type()==TechnicalDataModuleType.PACKAGE).singleElement().satisfies(m->assertThat(m.state()).isEqualTo(State.ERROR));
    assertThat(result.modules()).filteredOn(m->m.type()==TechnicalDataModuleType.SALARY).singleElement().satisfies(m->assertThat(m.state()).isEqualTo(State.MISSING));
  }
  @Test void changingManualLossDoesNotInvalidateSalaryOrBomChecks() {
    when(sources.previewDataSources(any())).thenReturn(List.of(fact(TechnicalDataModuleType.SALARY,TechnicalDataAvailability.MISSING,"salary"),
        fact(TechnicalDataModuleType.NET_LOSS,TechnicalDataAvailability.MISSING,"loss")));
    var a=service.preview(10L,request(null,"0.475"),actor);
    var b=service.preview(10L,request(null,"0.476"),actor);
    for(var type:List.of(TechnicalDataModuleType.SALARY,TechnicalDataModuleType.DRAWING_BOM,TechnicalDataModuleType.PRICE)) {
      assertThat(a.modules().stream().filter(m->m.type()==type).findFirst().orElseThrow().checkRevision())
          .isEqualTo(b.modules().stream().filter(m->m.type()==type).findFirst().orElseThrow().checkRevision());
    }
    assertThat(a.modules().get(7).checkRevision()).isNotEqualTo(b.modules().get(7).checkRevision());
  }
  @Test void financialRatioWaitDoesNotBlockOtherwiseCompleteTechnicalInputs() {
    when(sources.previewDataSources(any())).thenReturn(java.util.Arrays.stream(TechnicalDataModuleType.values())
        .filter(t->t!=TechnicalDataModuleType.PRICE).map(t->fact(t,TechnicalDataAvailability.AVAILABLE,t.name())).toList());
    var bom=new TechnicalDataBomPreviewService.Result(null,State.AVAILABLE,"U9","BOM",null,List.of(),List.of(),List.of(),null);
    when(boms.preview(any(),any(),any(),any())).thenReturn(bom);
    when(prices.preview(any(),any(),any(),any())).thenReturn(new TechnicalDataPricePreviewService.Result(null,bom,List.of(),
        Readiness.READY,Readiness.UNCONFIRMED,"ratio",List.of()));
    var result=service.preview(10L,request(null,null),actor);
    assertThat(result.technicalReadiness()).isEqualTo(Readiness.READY);
    assertThat(result.financialReadiness()).isEqualTo(Readiness.UNCONFIRMED);
    when(prices.preview(any(),any(),any(),any())).thenReturn(new TechnicalDataPricePreviewService.Result(null,bom,List.of(),
        Readiness.UNCONFIRMED,Readiness.UNCONFIRMED,"unknown",List.of("未完成")));
    assertThat(service.preview(10L,request(null,null),actor).technicalReadiness()).isEqualTo(Readiness.UNCONFIRMED);
  }
}
