package com.sanhua.marketingcost.service.reprice;

import com.sanhua.marketingcost.service.reprice.MonthlyRepriceObjectScope.Candidate;
import com.sanhua.marketingcost.service.reprice.MonthlyRepriceObjectScope.Group;
import java.time.YearMonth;
import java.util.*;

/** Retains the existing representative and gives each other frozen monthly origin its own input. */
final class MonthlyFirstQuoteTargets {
  record Target(Group group, boolean separateFirst) {}

  static List<Target> select(String unit, YearMonth targetMonth, List<Candidate> originals,
                             List<Candidate> historicalFirsts, Set<Long> firstVersions) {
    var groups=MonthlyRepriceObjectScope.discover(unit,targetMonth,originals).groups();
    var targets=new ArrayList<Target>();
    for (var group:groups) {
      var standard=group.selected();
      var regular=new ArrayList<Candidate>();
      for (var source:group.sources()) {
        if (source.costVersionId()!=standard.costVersionId() && firstVersions.contains(source.costVersionId()))
          targets.add(new Target(new Group(group.identity(),List.of(source)),true));
        else regular.add(source);
      }
      targets.add(new Target(new Group(group.identity(),regular),false));
    }
    for (var first:historicalFirsts) {
      var identity=MonthlyRepriceObjectScope.identity(unit,targetMonth,first.productCode(),first.customer(),first.source());
      targets.add(new Target(new Group(identity,List.of(first)),true));
    }
    return List.copyOf(targets);
  }
  private MonthlyFirstQuoteTargets() {}
}
