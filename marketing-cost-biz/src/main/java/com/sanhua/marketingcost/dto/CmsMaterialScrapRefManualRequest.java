package com.sanhua.marketingcost.dto;

/** 财务手填的映射。生效月份、业务单元及来源由服务端确定。 */
public record CmsMaterialScrapRefManualRequest(
    String materialCode, String materialName, String materialSpec, String materialUnit,
    String scrapCode, String scrapName, String scrapSpec, String scrapUnit) {}
