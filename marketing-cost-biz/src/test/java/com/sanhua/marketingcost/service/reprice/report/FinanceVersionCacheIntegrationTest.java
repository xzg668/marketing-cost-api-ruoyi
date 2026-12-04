package com.sanhua.marketingcost.service.reprice.report;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

@Testcontainers
class FinanceVersionCacheIntegrationTest {
  @Container static final MySQLContainer<?> mysql=new MySQLContainer<>(System.getProperty("mpp.mysql.image","mysql:8.0.36"));
  @Test void completedVersionsArePreparedOnceAndTransientFailureDoesNotExposePartialRows() {
    var ds=new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword());
    var ddl=new ResourceDatabasePopulator(new ClassPathResource("db/V408__monthly_finance_report.sql"));
    ddl.execute(ds);ddl.execute(ds);
    var db=new JdbcTemplate(ds);var projector=mock(FinanceSavedVersionFacts.class);
    var cache=new FinanceVersionCache(db,new DataSourceTransactionManager(ds),projector,new ObjectMapper().findAndRegisterModules());
    var m=new Material("A","部品",null,null,"只");var p=component(Category.PURCHASE,m,List.of(),7,new BigDecimal("4.200000"),null);
    var f=new Fact(Category.FINISHED,new Material("P","成品",null,null,"只"),List.of(),0,
        new Values(null,Map.of("MATERIAL",BigDecimal.ONE),null,null,null,null),List.of());
    var later=component(Category.PURCHASE,m,List.of(),8,new BigDecimal("9"),null);
    when(projector.read("COMMERCIAL",List.of(3L))).thenReturn(Map.of(3L,List.of(f,later,p)));
    cache.prepare("COMMERCIAL",List.of(3L,3L));cache.prepare("COMMERCIAL",List.of(3L));
    verify(projector,times(1)).read("COMMERCIAL",List.of(3L));
    assertThat(cache.facts("COMMERCIAL",List.of(new FinanceVersionCache.Key(3L,Category.PURCHASE,"A"))).values()).containsExactly(p);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM lp_fin_report_fact",Integer.class)).isEqualTo(2);
    when(projector.read("COMMERCIAL",List.of(4L))).thenThrow(new org.springframework.dao.TransientDataAccessResourceException("中断"))
        .thenReturn(Map.of(4L,List.of(f,p)));
    assertThatThrownBy(()->cache.prepare("COMMERCIAL",List.of(4L))).isInstanceOf(org.springframework.dao.TransientDataAccessException.class);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM lp_fin_report_fact WHERE version_id=4",Integer.class)).isZero();
    cache.prepare("COMMERCIAL",List.of(4L));
    assertThat(cache.facts("PLATE",List.of(new FinanceVersionCache.Key(4L,Category.PURCHASE,"A")))).isEmpty();
  }
}
