package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** 只供本机浏览器验收。临时数据库预先建好分派任务，独立 API、worker 和本机 OA 接收后续操作。 */
@EnabledIfSystemProperty(named = "technical.approval.browser.state", matches = ".+")
class TechnicalBomApprovalBrowserSession extends TechnicalBomApprovalIntegrationTest {
  @Test void browserApproval() throws Exception {
    var state = Path.of(System.getProperty("technical.approval.browser.state"));
    var release = Path.of(state + ".release");
    assertThat(Files.exists(state) || Files.exists(release)).isFalse();

    var reference = scenario("REFERENCE", "12");
    org.mockito.Mockito.reset(wire);
    createFixture(true);
    var upload = scenario("UPLOAD", "8");
    var uploadFile = Path.of(state + ".xlsx");
    Files.write(uploadFile, upload("4"));
    var cases = List.of(upload, reference);
    String password = UUID.randomUUID().toString();
    jdbc.update("UPDATE sys_user SET password=?, business_unit_type='COMMERCIAL' WHERE user_id=1",
        new BCryptPasswordEncoder().encode(password));
    jdbc.update("INSERT IGNORE INTO sys_user_role(user_id,role_id) VALUES(1,1)");

    var json = new ObjectMapper();
    Files.createFile(state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.writeString(state, json.writeValueAsString(Map.of(
        "cases", cases, "month", month, "username", "admin", "password", password,
        "uploadFile", uploadFile.toString(), "jdbcUrl", MYSQL.getJdbcUrl(),
        "dbUsername", MYSQL.getUsername(), "dbPassword", MYSQL.getPassword())));
    try {
      long deadline = System.nanoTime() + Duration.ofMinutes(55).toNanos();
      while (!Files.exists(release) && System.nanoTime() < deadline) Thread.sleep(500);
      assertThat(Files.exists(release)).isTrue();
      assertThat(json.readTree(Files.readString(release)).path("passed").asBoolean()).isTrue();
      for (var entry : cases) {
        var amount = jdbc.queryForObject("""
            SELECT SUM(p.amount) FROM lp_cost_run_part_item p JOIN lp_quote_cost_run_version v
              ON p.cost_run_version_id=v.id WHERE v.oa_form_item_id=? AND v.status='SUCCESS' AND p.part_code=?
            """, BigDecimal.class, entry.get("item"), entry.get("material"));
        assertThat(amount).isEqualByComparingTo((String) entry.get("amount"));
      }
    } finally {
      Files.deleteIfExists(state);
    }
  }

  private Map<String,Object> scenario(String mode, String amount) {
    return Map.of("mode", mode, "oaNo", code, "form", form, "item", item, "product", product,
        "task", task, "sample", sample, "material", material, "amount", amount);
  }
}
