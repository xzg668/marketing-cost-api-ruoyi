package com.sanhua.marketingcost.service.pricing.monthly;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.regex.Pattern;

/** The date embedded in a purchasing approval is separate from its execution period. */
public record PurchasePriceApproval(String documentNumber, LocalDate documentDate) {
  private static final Pattern NUMBER = Pattern.compile(
      "(?<![A-Za-z0-9])((?:GDJGCG05|DDJGCG05|CGDDCG05|JTJGCG05)([0-9]{8})[0-9]{4})$");
  private static final Pattern PREFIX = Pattern.compile("GDJGCG05|DDJGCG05|CGDDCG05|JTJGCG05");
  private static final Comparator<PurchasePriceApproval> BY_DATE = Comparator.nullsFirst(
      Comparator.comparing(PurchasePriceApproval::documentDate));

  public static PurchasePriceApproval parse(String source) {
    if (source == null) return null;
    var match = NUMBER.matcher(source.strip());
    if (!match.find()) return null;
    try {
      return new PurchasePriceApproval(match.group(1), LocalDate.parse(match.group(2), DateTimeFormatter.BASIC_ISO_DATE));
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  public static boolean availableBefore(String source, YearMonth month) {
    var approval = parse(source);
    if (approval != null) return approval.documentDate().isBefore(month.atDay(1));
    // Old sources may have no approval number. A malformed approval cannot be used as a legacy row.
    return source == null || !PREFIX.matcher(source).find();
  }

  public static int compareDates(String first, String second) {
    return BY_DATE.compare(parse(first), parse(second));
  }
}
