package com.sanhua.marketingcost.integration.oa.directory;

import java.util.List;

public record OaPersonDirectoryOption(
    Long userId,
    String employeeNo,
    String name,
    String position,
    String department,
    String targetDepartment,
    List<String> departmentIds) {}
