package com.sanhua.marketingcost.integration.oa.directory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

public record OaDirectoryPerson(
    String oaUserId,
    String employeeNo,
    String name,
    String positionName,
    String positionId,
    String employmentStatus,
    List<String> targetDepartmentPaths,
    List<String> actualDepartmentPaths,
    List<String> oaDepartmentIds,
    List<String> targetDepartmentIds,
    List<String> matchTypes) {

  OaDirectoryPerson withPreviousDepartments(List<String> targets, List<String> paths, List<String> ids,
      List<String> targetIds, List<String> matches) {
    if (ids.size() != paths.size() || oaDepartmentIds.size() != actualDepartmentPaths.size())
      throw new OaPersonDirectoryException("人员归属与 OA 部门编号不一致，请先核对人员目录");
    var combinedIds = new ArrayList<>(ids);
    var combinedPaths = new ArrayList<>(paths);
    for (int i = 0; i < oaDepartmentIds.size(); i++) {
      String id = oaDepartmentIds.get(i);
      int position = combinedIds.indexOf(id);
      if (position < 0) {
        combinedIds.add(id);
        combinedPaths.add(actualDepartmentPaths.get(i));
      } else {
        combinedPaths.set(position, actualDepartmentPaths.get(i));
      }
    }
    return new OaDirectoryPerson(oaUserId, employeeNo, name, positionName, positionId, employmentStatus,
        union(targets, targetDepartmentPaths), combinedPaths, combinedIds,
        union(targetIds, targetDepartmentIds), union(matches, matchTypes));
  }

  private static List<String> union(List<String> previous, List<String> current) {
    var values = new LinkedHashSet<>(previous);
    values.addAll(current);
    return List.copyOf(values);
  }
}
