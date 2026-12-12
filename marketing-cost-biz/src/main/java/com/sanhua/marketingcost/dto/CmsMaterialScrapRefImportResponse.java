package com.sanhua.marketingcost.dto;

import java.util.List;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CmsMaterialScrapRefImportResponse {
  private List<String> skippedRowReasons = List.of();
  private String status;
  private int sourceRowCount;
  private int effectiveRowCount;
  private int skippedRowCount;
  private int conflictRowCount;
  private int updatedMappingCount;
}
