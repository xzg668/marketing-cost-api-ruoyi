package com.sanhua.marketingcost.service.pricing.household;

import com.sanhua.marketingcost.service.pricing.InquiryMaterial;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellReference;

/** 模板和财务原稿共用六个固定列，费用率的位置随原稿版本变化。 */
record HouseholdInquirySheetHeader(Row row, int rateColumn) {
  private static final Pattern SPACES = Pattern.compile("\\s+");
  private static final Map<Integer, String> FIXED = Map.of(
      0, "料号", 1, "名称", 2, "规格", 4, "报价总成本（含两项费用、不含运费）", 5, "铜重（克）", 6, "锌重（克）");

  static List<HouseholdInquirySheetHeader> find(Workbook book) {
    var headers = new ArrayList<HouseholdInquirySheetHeader>();
    Row closest = null;
    int best = 0;
    for (Sheet sheet : book) {
      for (Row row : sheet) {
        int matches = 0;
        for (var field : FIXED.entrySet()) {
          if (field.getValue().equals(label(row.getCell(field.getKey())))) matches++;
        }
        if (matches > best) {
          best = matches;
          closest = row;
        }
        if (matches == FIXED.size()) {
          var rates = rateColumns(row);
          if (rates.size() == 1) {
            headers.add(new HouseholdInquirySheetHeader(row, rates.getFirst()));
            break;
          }
        }
      }
    }
    if (headers.isEmpty()) throw new IllegalArgumentException(missingHeaderMessage(closest));
    return headers;
  }

  private static List<Integer> rateColumns(Row row) {
    var matches = new ArrayList<Integer>();
    for (Cell cell : row) {
      String name = label(cell).replace('％', '%');
      if ("两项费用比例".equals(name) || "两项费用比例%".equals(name)) matches.add(cell.getColumnIndex());
    }
    return matches;
  }

  private static String missingHeaderMessage(Row row) {
    if (row == null) return "未找到家用询价表头，请保留填写模板中的料号、名称、规格、报价总成本、铜重、锌重和两项费用比例列";
    var missing = new ArrayList<String>();
    FIXED.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(field -> {
      if (!field.getValue().equals(label(row.getCell(field.getKey())))) {
        String address = CellReference.convertNumToColString(field.getKey()) + (row.getRowNum() + 1);
        missing.add(address + "应为「" + field.getValue() + "」");
      }
    });
    if (rateColumns(row).size() != 1) missing.add("须有且仅有一列「两项费用比例」，列名可带 %");
    return "工作表「" + row.getSheet().getSheetName() + "」第" + (row.getRowNum() + 1) + "行表头不符合模板，" + String.join("，", missing);
  }

  static String normalize(String label) {
    return SPACES.matcher(label).replaceAll("");
  }

  private static String label(Cell cell) {
    return cell != null && cell.getCellType() == CellType.STRING
        ? InquiryMaterial.header(normalize(cell.getStringCellValue())) : "";
  }
}
