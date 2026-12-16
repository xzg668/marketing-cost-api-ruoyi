package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.dto.CostRunFeeQuery.PropertyContext;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/** 按当前业务单元维护。配置跨年生效，导入只增改文件内的型号。 */
@Service
public class SpecialModelPropertyService {
  private final JdbcTemplate db;
  public SpecialModelPropertyService(JdbcTemplate db) { this.db = db; }

  public record Entry(long id, long revision, String productModel, String productAttr) {}
  public record Input(String productModel, String productAttr, Long revision) {}
  private record Config(String model, String key, String attr) {}

  public List<Entry> list(String unit) {
    return db.query("""
        SELECT id, revision, product_model, product_attr FROM lp_special_model_property
         WHERE business_unit_type=? ORDER BY updated_at DESC, id DESC
        """, (r, i) -> new Entry(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4)), unit);
  }

  public void save(String unit, Long id, Input input) {
    var config = validate(input.productModel(), input.productAttr(), "");
    try {
      if (id == null) {
        db.update("INSERT INTO lp_special_model_property (business_unit_type,product_model,model_key,product_attr) VALUES (?,?,?,?)",
            unit, config.model(), config.key(), config.attr());
      } else {
        if (input.revision() == null || input.revision() < 1) throw stale();
        int count = db.update("""
            UPDATE lp_special_model_property SET product_model=?, model_key=?, product_attr=?, revision=revision+1
             WHERE id=? AND revision=? AND business_unit_type=?
            """, config.model(), config.key(), config.attr(), id, input.revision(), unit);
        if (count != 1) throw stale();
      }
    } catch (DuplicateKeyException duplicate) {
      throw new IllegalArgumentException("该型号已配置，请在原记录上编辑");
    }
  }

  public void delete(String unit, long id, long revision) {
    int count = db.update("DELETE FROM lp_special_model_property WHERE id=? AND revision=? AND business_unit_type=?",
        id, revision, unit);
    if (count != 1) throw stale();
  }

  private static IllegalArgumentException stale() {
    return new IllegalArgumentException("型号配置已变更，请刷新后重试");
  }

  @Transactional(rollbackFor = Exception.class)
  public int importFile(String unit, MultipartFile file) {
    var rows = parse(file);
    db.batchUpdate("""
        INSERT INTO lp_special_model_property (business_unit_type,product_model,model_key,product_attr)
        VALUES (?,?,?,?) AS incoming
        ON DUPLICATE KEY UPDATE product_model=incoming.product_model, product_attr=incoming.product_attr,
                                revision=lp_special_model_property.revision+1
        """, rows, 500, (statement, row) -> {
      statement.setString(1, unit);
      statement.setString(2, row.model());
      statement.setString(3, row.key());
      statement.setString(4, row.attr());
    });
    return rows.size();
  }

  private static List<Config> parse(MultipartFile file) {
    if (file == null || file.isEmpty()) throw new IllegalArgumentException("请上传填写好的 Excel 文件");
    var rows = new LinkedHashMap<String, Config>();
    var formatter = new DataFormatter(Locale.CHINA);
    try (var input = file.getInputStream(); var book = WorkbookFactory.create(input)) {
      if (book.getNumberOfSheets() == 0) throw new IllegalArgumentException("找不到工作表");
      var sheet = book.getSheetAt(0);
      var header = sheet.getRow(0);
      if (header == null) throw new IllegalArgumentException("首行需要包含型号和产品属性");
      int model = -1, attr = -1;
      for (Cell cell : header) {
        switch (formatter.formatCellValue(cell).strip()) {
          case "型号", "产品型号", "三花型号" -> {
            if (model >= 0) throw new IllegalArgumentException("型号列重复，请只保留一列");
            model = cell.getColumnIndex();
          }
          case "产品属性" -> {
            if (attr >= 0) throw new IllegalArgumentException("产品属性列重复，请只保留一列");
            attr = cell.getColumnIndex();
          }
          default -> { /* 财务表可能同时带有其他说明列。 */ }
        }
      }
      if (model < 0 || attr < 0) throw new IllegalArgumentException("首行需要包含型号和产品属性");
      for (var row : sheet) {
        if (row.getRowNum() == 0) continue;
        String line = "第 " + (row.getRowNum() + 1) + " 行，";
        String name = text(row.getCell(model), line, formatter);
        String value = text(row.getCell(attr), line, formatter);
        if (name.isBlank() && value.isBlank()) continue;
        var config = validate(name, value, line);
        if (rows.putIfAbsent(config.key(), config) != null) {
          throw new IllegalArgumentException(line + "型号 " + config.model() + " 重复，请只保留一行");
        }
      }
    } catch (IOException | org.apache.poi.EncryptedDocumentException | org.apache.poi.EmptyFileException e) {
      throw new IllegalArgumentException("无法读取文件，请上传未加密的 Excel 表格");
    }
    if (rows.isEmpty()) throw new IllegalArgumentException("表格中没有可导入的型号");
    return List.copyOf(rows.values());
  }

  private static String text(Cell cell, String line, DataFormatter formatter) {
    if (cell == null) return "";
    if (cell.getCellType() == CellType.FORMULA || cell.getCellType() == CellType.ERROR) {
      throw new IllegalArgumentException(line + "请将型号和产品属性粘贴为实际值");
    }
    return formatter.formatCellValue(cell).strip();
  }

  private static Config validate(String model, String attr, String line) {
    String key = PropertyContext.modelKey(model);
    if (key == null) throw new IllegalArgumentException(line + "请填写型号");
    if (key.length() > 255 || model.strip().length() > 255) throw new IllegalArgumentException(line + "型号不能超过 255 个字符");
    String normalized = switch (attr == null ? "" : attr.strip()) {
      case "非标准品", "非标品" -> "非标品";
      case "标准品" -> "标准品";
      default -> throw new IllegalArgumentException(line + "产品属性请填写标准品或非标品");
    };
    return new Config(model.strip(), key, normalized);
  }
}
