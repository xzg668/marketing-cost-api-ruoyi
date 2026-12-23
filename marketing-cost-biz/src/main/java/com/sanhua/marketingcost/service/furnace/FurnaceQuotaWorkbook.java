package com.sanhua.marketingcost.service.furnace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import org.apache.poi.openxml4j.exceptions.OpenXML4JException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.xml.sax.SAXException;

/** 财务整本只解析「炉焊日耗定额」。第二种格式为页面下载的一年一行模板。 */
public final class FurnaceQuotaWorkbook {
  private static final String ORIGINAL = "炉焊日耗定额";
  private static final String TEMPLATE = "炉焊单班能耗定额 · 各炉型共用";
  private static final String[] HEADERS = {"年度", "炉型", "隧道炉功率(kW)", "氨分解炉功率(kW)", "日耗用电(度)",
      "电价(元/度)", "电费调整(%)", "液氨日用量(千克)", "液氨单价(元/千克)", "每日班次", "液氨料号", "电费料号", "备注"};
  private static final Pattern TITLE = Pattern.compile("商用四通阀事业部([0-9]{4})年炉焊液氨[、,，]电费单班耗用定额");
  private static final Pattern ELECTRICITY = Pattern.compile("D([0-9]+)\\*([0-9.]+)\\*\\(1([+-][0-9.]+)%\\)");
  private static final Pattern AMMONIA = Pattern.compile("F([0-9]+)\\*([0-9.]+)");
  private static final Pattern SHIFTS = Pattern.compile("E([0-9]+)/([0-9]+)");

  private FurnaceQuotaWorkbook() {}

  public record Line(int row, FurnaceQuota quota) {}
  public record Upload(String filename, List<Line> lines) {}

  public static Upload parse(Path path, String filename) {
    String name = filename.replace('\\', '/');
    name = name.substring(name.lastIndexOf('/') + 1);
    if (name.length() > 255) throw new IllegalArgumentException("请缩短文件名至 255 个字符以内");
    // 财务文件还有用量汇总、透视表等大页。用只读的 ZIP 部件流，避免把整本加载到堆内。
    try (var pkg = OPCPackage.open(path.toFile(), PackageAccess.READ)) {
      var sheets = (XSSFReader.SheetIterator) new XSSFReader(pkg).getSheetsData();
      while (sheets.hasNext()) {
        try (var stream = sheets.next()) {
          String sheet = sheets.getSheetName();
          if (!ORIGINAL.equals(sheet) && !TEMPLATE.equals(sheet)) continue;
          var rows = readRows(stream, new ReadOnlySharedStringsTable(pkg, false));
          return new Upload(name, ORIGINAL.equals(sheet) ? original(rows) : templateRows(rows));
        }
      }
    } catch (IOException | OpenXML4JException | XMLStreamException | SAXException
             | org.apache.poi.UnsupportedFileFormatException | IndexOutOfBoundsException ex) {
      throw new IllegalArgumentException("无法读取工作簿，请检查文件是否为有效的 .xlsx", ex);
    }
    throw new IllegalArgumentException("请选择含「炉焊日耗定额」的财务原稿或下载的年度模板");
  }

  // 保存原始数值与公式表达式。整元显示格式和 Excel 旧缓存均不参与核算。
  private static Map<Integer, String[]> readRows(InputStream stream, ReadOnlySharedStringsTable strings)
      throws XMLStreamException {
    var factory = XMLInputFactory.newFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    var xml = factory.createXMLStreamReader(stream);
    Map<Integer, String[]> rows = new TreeMap<>();
    try {
      while (xml.hasNext()) {
        if (xml.next() != XMLStreamConstants.START_ELEMENT || !"c".equals(xml.getLocalName())) continue;
        var ref = new CellReference(xml.getAttributeValue(null, "r"));
        int col = ref.getCol();
        if (col < 0 || col >= HEADERS.length) continue;
        String type = xml.getAttributeValue(null, "t");
        String value = "", formula = null;
        while (xml.hasNext()) {
          int token = xml.next();
          if (token == XMLStreamConstants.END_ELEMENT && "c".equals(xml.getLocalName())) break;
          if (token != XMLStreamConstants.START_ELEMENT) continue;
          switch (xml.getLocalName()) {
            case "f" -> formula = xml.getElementText();
            case "v" -> value = xml.getElementText();
            case "t" -> value += xml.getElementText();
          }
        }
        if (formula != null) value = "=" + formula;
        else if ("s".equals(type) && !value.isEmpty()) value = strings.getItemAt(Integer.parseInt(value)).getString();
        if (value.isBlank()) continue;
        // Excel 的整数也可能写成 2027.0、3.0 或科学计数法，文本料号则原样保留。
        if (formula == null && (type == null || "n".equals(type))) {
          var numeric = new BigDecimal(value);
          if (Math.abs((long) numeric.scale()) > 320) throw new IllegalArgumentException("请核对 " + ref.formatAsString() + " 数值");
          value = FurnaceQuota.plain(numeric);
        }
        if ("e".equals(type) || "b".equals(type)) throw new IllegalArgumentException(ref + " 单元格内容错误");
        if (rows.size() >= 1000) throw new IllegalArgumentException("工作表超过 1000 行，请核对定额表");
        rows.computeIfAbsent(ref.getRow() + 1, k -> emptyRow())[col] = value.strip();
      }
      return rows;
    } finally {
      xml.close();
    }
  }

  private static String[] emptyRow() {
    var row = new String[HEADERS.length];
    Arrays.fill(row, "");
    return row;
  }

  private static List<Line> templateRows(Map<Integer, String[]> rows) {
    if (!Arrays.equals(HEADERS, rows.get(1))) throw new IllegalArgumentException("表头不匹配，请下载最新年度模板");
    List<Line> lines = new ArrayList<>();
    rows.forEach((row, c) -> {
      if (row > 1) add(lines, row, new FurnaceQuota.Input(c[0], c[1], c[2], c[3], c[4], c[5],
          c[6].replaceFirst("[%％]$", ""), c[7], c[8], c[9], c[10], c[11], c[12]));
    });
    return checked(lines);
  }

  private static List<Line> original(Map<Integer, String[]> rows) {
    List<Line> lines = new ArrayList<>();
    for (var entry : rows.entrySet()) {
      int start = entry.getKey();
      String title = entry.getValue()[0].replaceAll("\\s+", "");
      Matcher match = TITLE.matcher(title);
      if (!match.matches()) {
        if (title.contains("炉焊") && title.contains("定额")) throw new IllegalArgumentException("请核对第 " + start + " 行的事业部和年度");
        continue;
      }
      int row = start + 3;
      String[] h = rows.getOrDefault(row - 1, emptyRow());
      if (!h[1].contains("隧道炉功率") || !h[2].contains("氨分解炉功率") || !h[3].contains("日耗用电")
          || !h[5].contains("液氨日用量") || !h[7].contains("电费单班") || !h[8].contains("液氨单班")) {
        throw new IllegalArgumentException("请核对第 " + (row - 1) + " 行的炉焊定额表头");
      }
      String[] c = rows.getOrDefault(row, emptyRow());
      var power = formula(c[4], ELECTRICITY, row, "E");
      var ammonia = formula(c[6], AMMONIA, row, "G");
      String shifts = formula(c[7], SHIFTS, row, "H").group(2);
      if (!normalize(c[8]).equals("=G" + row + "/" + shifts)) {
        throw new IllegalArgumentException("请核对 I" + row + " 液氨单班公式和班次");
      }
      add(lines, row, new FurnaceQuota.Input(match.group(1), c[0], c[1], c[2], c[3], power.group(2),
          power.group(3), c[5], ammonia.group(2), shifts, c[11], c[12], c[9]));
    }
    return checked(lines);
  }

  private static Matcher formula(String cell, Pattern pattern, int row, String column) {
    String value = normalize(cell);
    var match = pattern.matcher(value.startsWith("=") ? value.substring(1) : "");
    if (!match.matches() || !Integer.toString(row).equals(match.group(1))) {
      throw new IllegalArgumentException("请核对 " + column + row + " 的原稿公式，或用年度模板填写单价、调整比例和班次");
    }
    return match;
  }

  private static String normalize(String value) {
    return value.replaceAll("[\\s$]", "").toUpperCase(Locale.ROOT);
  }

  private static void add(List<Line> lines, int row, FurnaceQuota.Input input) {
    try {
      lines.add(new Line(row, FurnaceQuota.calculate(input)));
    } catch (IllegalArgumentException ex) {
      throw new IllegalArgumentException("第 " + row + " 行：" + ex.getMessage(), ex);
    }
  }

  private static List<Line> checked(List<Line> lines) {
    if (lines.isEmpty()) throw new IllegalArgumentException("未找到年度定额，请检查年度标题和数据行");
    var years = new HashMap<String, Integer>();
    for (var line : lines) {
      String year = line.quota().input().year();
      var first = years.putIfAbsent(year, line.row());
      if (first != null) throw new IllegalArgumentException(year + " 年重复，请核对第 " + first + " 行和第 " + line.row() + " 行");
    }
    return lines;
  }

  public static byte[] template() throws IOException {
    try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      var sheet = book.createSheet(TEMPLATE);
      var header = sheet.createRow(0);
      header.setHeightInPoints(26);
      var font = book.createFont();
      font.setBold(true);
      font.setColor(IndexedColors.WHITE.getIndex());
      var style = book.createCellStyle();
      style.setFont(font);
      style.setFillForegroundColor(IndexedColors.DARK_TEAL.getIndex());
      style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
      var text = book.createCellStyle();
      text.setDataFormat(book.createDataFormat().getFormat("@"));
      for (int i = 0; i < HEADERS.length; i++) {
        var cell = header.createCell(i);
        cell.setCellValue(HEADERS[i]);
        cell.setCellStyle(style);
        sheet.setColumnWidth(i, (i == 12 ? 36 : i < 2 || i == 9 ? 13 : 23) * 256);
        if (i == 6 || i == 10 || i == 11) sheet.setDefaultColumnStyle(i, text);
      }
      sheet.createFreezePane(2, 1);
      var instructions = book.createSheet("填写说明");
      instructions.setColumnWidth(0, 100 * 256);
      String[] notes = {"炉焊单班能耗定额 · 各炉型共用", "每年一行，A 至 J 必填，K 至 M 选填。重复导入同一年将按预览更新。",
          "单价均为不含税价。电费调整填百分数，上调 15.61% 填 15.61，下调 5.13% 填 -5.13，不调填 0。",
          "每日班次填写正整数。系统按日费用除以班次核算，功率只作设备资料。"};
      for (int i = 0; i < notes.length; i++) instructions.createRow(i).createCell(0).setCellValue(notes[i]);
      book.write(out);
      return out.toByteArray();
    }
  }
}
