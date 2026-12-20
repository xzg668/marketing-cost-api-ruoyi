package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.CmsMaterialScrapRefImportRequest;
import com.sanhua.marketingcost.dto.CmsMaterialScrapRefImportResponse;
import com.sanhua.marketingcost.dto.CmsMaterialScrapRefManualRequest;
import java.io.InputStream;

public interface CmsMaterialScrapRefImportService {
  void addManualMapping(CmsMaterialScrapRefManualRequest mapping, String businessUnitType);

  CmsMaterialScrapRefImportResponse importExcel(InputStream input, String businessUnitType);

  CmsMaterialScrapRefImportResponse importSourceRows(CmsMaterialScrapRefImportRequest request);
}
