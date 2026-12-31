package com.sanhua.marketingcost.service.quotefinal;

import java.util.*;
import java.util.regex.Pattern;

/** 区分整单办理、按事业部转交和 OA 已分别分发的本人待办。 */
public record DivisionHandoff(List<String> mine, List<DivisionQuoters.Account> next, boolean personalSelection) {
  private static final Pattern SEPARATOR = Pattern.compile("[,，、;；|\\r\\n]+(?![^()（）]*[)）])");
  static final DivisionHandoff WHOLE = new DivisionHandoff(List.of(), List.of(), false);

  static List<String> divisions(String source) {
    if (source == null) return List.of();
    // 旧来单在事业部列表后附核算员姓名，显示名称不能作为办理身份。
    String names = source.split("\\s+成本核算员\\s+", 2)[0].replaceAll("(?<=事业部)\\s+", "、");
    return SEPARATOR.splitAsStream(names).map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
  }

  static boolean usesPersonalSelection(String process, List<String> divisions) {
    // FI-SC-006 只填主事业部时，syb 表示型号最多的事业部，不能用它推断其他产品的办理人。
    return "FI-SR-005".equals(process)
        || "FI-SC-006".equals(process) && divisions.size() == 1 && !isPlate(divisions.getFirst());
  }

  private static boolean isPlate(String division) {
    return division.startsWith("板换事业部");
  }

  static DivisionHandoff personal(String process, List<String> divisions,
      Map<String,DivisionQuoters.Account> people, long userId) {
    if (divisions.isEmpty()) throw new IllegalArgumentException("本单缺少事业部，无法确定提交报价员");
    var mine = people.entrySet().stream().filter(entry -> entry.getValue().userId() == userId)
        .map(Map.Entry::getKey).sorted().toList();
    if (mine.isEmpty() || mine.stream().anyMatch(DivisionHandoff::isPlate)) {
      throw new IllegalArgumentException("本单仅限已配置的非板换事业部报价员提交");
    }
    // 家用的所属事业部是完整办理范围。商用 006 单选只代表型号最多的主事业部。
    if ("FI-SR-005".equals(process)) {
      mine = mine.stream().filter(divisions::contains).toList();
      if (mine.isEmpty()) throw new IllegalArgumentException("仅本单所属事业部的报价员可提交成本到 OA");
    }
    return new DivisionHandoff(mine, List.of(), true);
  }

  static DivisionHandoff resolve(List<String> divisions, Map<String,DivisionQuoters.Account> people,
      Set<String> completed, long userId, boolean multi) {
    if (divisions.isEmpty()) throw new IllegalArgumentException("本单缺少事业部，无法确定提交报价员");
    List<String> mine = new ArrayList<>();
    Map<String,DivisionQuoters.Account> remaining = new LinkedHashMap<>();
    for (String division : divisions) {
      if (completed.contains(division)) continue;
      var account = people.get(division);
      if (account == null && "板换事业部-直销产品".equals(division)) account = people.get("板换事业部");
      if (account == null) {
        if (!multi && divisions.size() > 1) continue;
        throw new IllegalArgumentException(division + "缺少有效报价员，请核对事业部报价员配置、账号和工号");
      }
      if (account.userId() == userId) mine.add(division);
      else if (multi) remaining.putIfAbsent(account.employeeNo(), account);
    }
    if (mine.isEmpty()) throw new IllegalArgumentException("本单没有需要您提交的事业部，请核对本轮办理人");
    return multi ? new DivisionHandoff(List.copyOf(mine), List.copyOf(remaining.values()), false) : WHOLE;
  }

  boolean requiresSelection() { return !mine.isEmpty(); }
  boolean requiresAllRemaining() { return !personalSelection && next.isEmpty(); }
}
