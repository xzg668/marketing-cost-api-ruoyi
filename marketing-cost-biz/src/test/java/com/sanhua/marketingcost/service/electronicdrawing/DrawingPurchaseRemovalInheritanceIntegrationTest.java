package com.sanhua.marketingcost.service.electronicdrawing;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.mapper.ElectronicDrawingSourceNodeMapper;
import java.util.Set;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("integration")
@Testcontainers
class DrawingPurchaseRemovalInheritanceIntegrationTest {
  @Container static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36");
  private static SqlSessionFactory sessions;
  private static final String COMPOSITION = "6c33a1a4ed47cc514c404edac6091e133b058d272542a69a15b1f5384dab9b0e";

  @BeforeAll
  static void prepare() throws Exception {
    var data = new UnpooledDataSource(MYSQL.getDriverClassName(), MYSQL.getJdbcUrl(),
        MYSQL.getUsername(), MYSQL.getPassword());
    var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), data));
    config.addMapper(BusinessChangeLogMapper.class);
    config.addMapper(ElectronicDrawingSourceNodeMapper.class);
    sessions = new SqlSessionFactoryBuilder().build(config);
    try (var conn = data.getConnection(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE lp_quote_bom_supplement_version (id BIGINT PRIMARY KEY, reused_from_version_id BIGINT, preparation_id BIGINT, composition_fingerprint VARCHAR(64), oa_form_item_id BIGINT, oa_no VARCHAR(80))");
      sql.execute("CREATE TABLE lp_business_change_log (biz_domain VARCHAR(30), biz_type VARCHAR(40), biz_id BIGINT, oa_no VARCHAR(80), before_value VARCHAR(150), after_value VARCHAR(100))");
      sql.execute("CREATE TABLE lp_quote_bom_supplement_detail (supplement_version_id BIGINT, oa_form_item_id BIGINT, path VARCHAR(100), source_electronic_node_id BIGINT, level INT, node_source_type VARCHAR(30))");
      sql.execute("""
          INSERT INTO lp_quote_bom_supplement_version VALUES
            (107,NULL,7,'A',749,'006'),(142,107,7,'A',749,'006'),(143,142,7,'A',749,'006'),
            (144,143,7,'A',749,'006'),(145,144,7,'B',749,'006'),(146,145,7,'A',749,'006'),
            (147,NULL,7,'A',749,'006'),(148,144,7,NULL,749,'006'),(149,144,8,'A',749,'006')
          """);
      sql.execute("""
          INSERT INTO lp_business_change_log VALUES
            ('QUOTE_BOM','DRAWING_PURCHASE_REMOVAL',749,'006','2026-12|210|SUPPLEMENT_VERSION:107','/product/blank/'),
            ('QUOTE_BOM','DRAWING_PURCHASE_REMOVAL',749,'006','2026-12|210|SUPPLEMENT_VERSION:142','/product/ball/'),
            ('QUOTE_BOM','DRAWING_PURCHASE_REMOVAL',749,'006','2026-12|210|SUPPLEMENT_VERSION:143','/product/blank/')
          """);
      sql.execute("""
          INSERT INTO lp_quote_bom_supplement_detail VALUES
            (144,749,'/product/blank/',3310,1,'E_DRAWING'),(144,749,'/product/ball/',3312,1,'E_DRAWING'),
            (144,749,'/product/assembly/ball/',3291,2,'E_DRAWING')
          """);
      sql.execute("""
          INSERT INTO lp_quote_bom_supplement_version VALUES
            (150,NULL,9,'%1$s',849,'002'),(151,150,9,'%1$s',849,'002'),
            (152,151,9,'changed',849,'002'),(153,152,9,'%1$s',849,'002'),
            (154,151,10,'%1$s',849,'002'),(155,NULL,9,'%1$s',849,'002'),
            (156,151,9,NULL,849,'002')
          """.formatted(COMPOSITION));
      sql.execute("""
          INSERT INTO lp_business_change_log VALUES
            ('QUOTE_BOM','DRAWING_PURCHASE_REMOVAL',849,'002','2026-12|210|ED_DRAFT:150:%s','/model/direct-blank/'),
            ('QUOTE_BOM','DRAWING_PURCHASE_REMOVAL',849,'002','2026-12|210|ED_DRAFT:150:stale','/model/other/'),
            ('QUOTE_BOM','DRAWING_PURCHASE_REMOVAL',849,'002','2026-12|220|ED_DRAFT:150:%s','/model/other-org/'),
            ('QUOTE_BOM','DRAWING_PURCHASE_REMOVAL',849,'002','2027-01|210|ED_DRAFT:150:%s','/model/other-month/'),
            ('QUOTE_BOM','DRAWING_PURCHASE_REMOVAL',850,'002','2026-12|210|ED_DRAFT:150:%s','/model/other-item/')
          """.formatted(COMPOSITION.substring(0, 32), COMPOSITION.substring(0, 32),
              COMPOSITION.substring(0, 32), COMPOSITION.substring(0, 32)));
      sql.execute("""
          INSERT INTO lp_quote_bom_supplement_detail VALUES
            (150,849,'/model/direct-blank/',4155,1,'E_DRAWING'),
            (150,849,'/model/assembly/blank/',4156,2,'E_DRAWING'),
            (151,849,'/model/direct-blank/',4255,1,'E_DRAWING'),
            (151,849,'/model/assembly/blank/',4256,2,'E_DRAWING')
          """);
    }
  }

  @Test void firstPublicationAndSameCompositionReuseKeepTheDraftDeletion() {
    try (var session = sessions.openSession()) {
      var changes = session.getMapper(BusinessChangeLogMapper.class);
      var nodes = session.getMapper(ElectronicDrawingSourceNodeMapper.class);
      for (String batch : new String[]{"ED_DRAFT:150:" + COMPOSITION.substring(0, 32),
          "SUPPLEMENT_VERSION:150", "SUPPLEMENT_VERSION:151"}) {
        assertThat(changes.removedDrawingPurchasePaths(849L, "002", "2026-12", "210", batch))
            .as(batch).containsExactly("/model/direct-blank/");
      }
      assertThat(nodes.removedPurchaseNodes(849L, "002", "2026-12", "210", 150L)).containsExactly(4155L);
      assertThat(nodes.removedPurchaseNodes(849L, "002", "2026-12", "210", 151L)).containsExactly(4255L);
    }
  }

  @Test void aDraftDeletionStopsAtCompositionAndSourceBoundaries() {
    try (var session = sessions.openSession()) {
      var changes = session.getMapper(BusinessChangeLogMapper.class);
      for (long version : new long[]{152, 153, 154, 155, 156}) {
        assertThat(changes.removedDrawingPurchasePaths(849L, "002", "2026-12", "210",
            "SUPPLEMENT_VERSION:" + version)).as("version %d", version).isEmpty();
      }
    }
  }

  @Test void supplementPricePreviewHonorsOnlyTheCurrentDrawingAndItsMatchingPredecessors() {
    try (var session = sessions.openSession()) {
      var changes = session.getMapper(BusinessChangeLogMapper.class);
      for (String batch : new String[]{"ED_PREVIEW:150", "ED_PREVIEW:151"}) {
        assertThat(changes.removedDrawingPurchasePaths(849L, "002", "2026-12", "210", batch))
            .as(batch).containsExactly("/model/direct-blank/");
      }
      for (long version : new long[]{152, 153, 154, 155, 156}) {
        assertThat(changes.removedDrawingPurchasePaths(849L, "002", "2026-12", "210", "ED_PREVIEW:" + version))
            .as("preview of version %d", version).isEmpty();
      }
      assertThat(changes.removedDrawingPurchasePaths(749L, "006", "2026-12", "210", "ED_PREVIEW:144"))
          .containsExactlyInAnyOrder("/product/blank/", "/product/ball/");
      assertThat(changes.removedDrawingPurchasePaths(749L, "006", "2027-01", "210", "ED_PREVIEW:144")).isEmpty();
      assertThat(changes.removedDrawingPurchasePaths(749L, "006", "2026-12", "220", "ED_PREVIEW:144")).isEmpty();
      assertThat(changes.removedDrawingPurchasePaths(749L, "006", "2026-12", "210", "TB:PREVIEW")).isEmpty();
    }
  }

  @Test void repeatedCostingReadsPriorDecisionsAndTheCurrentTechnicalNodes() {
    try (var session = sessions.openSession()) {
      var changes = session.getMapper(BusinessChangeLogMapper.class);
      var nodes = session.getMapper(ElectronicDrawingSourceNodeMapper.class);
      assertThat(paths(changes,107)).containsExactly("/product/blank/");
      assertThat(paths(changes,144)).containsExactlyInAnyOrder("/product/blank/", "/product/ball/");
      assertThat(nodes.removedPurchaseNodes(749L,"006","2026-12","210",144L))
          .containsExactlyInAnyOrder(3310L,3312L);
    }
  }

  @Test void changedOrUnrelatedDrawingsAndOtherQuoteScopesKeepTheirRows() {
    try (var session = sessions.openSession()) {
      var changes = session.getMapper(BusinessChangeLogMapper.class);
      for (long version : new long[]{145,146,147,148,149}) {
        assertThat(paths(changes,version)).as("version %d",version).isEmpty();
      }
      String batch = "SUPPLEMENT_VERSION:144";
      assertThat(changes.removedDrawingPurchasePaths(749L,"006","2027-01","210",batch)).isEmpty();
      assertThat(changes.removedDrawingPurchasePaths(749L,"006","2026-12","999",batch)).isEmpty();
      assertThat(changes.removedDrawingPurchasePaths(750L,"006","2026-12","210",batch)).isEmpty();
      assertThat(changes.removedDrawingPurchasePaths(749L,"007","2026-12","210",batch)).isEmpty();
    }
  }

  private static Set<String> paths(BusinessChangeLogMapper changes, long version) {
    return changes.removedDrawingPurchasePaths(749L,"006","2026-12","210","SUPPLEMENT_VERSION:"+version);
  }
}
