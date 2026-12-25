package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataAttachmentStore;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskException;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import org.springframework.http.*;

final class TechnicalBomHttp {
  private TechnicalBomHttp() {}

  static ResponseEntity<?> download(Supplier<TechnicalDataAttachmentStore.StoredFile> action) {
    var result=execute(action); if(result.getCode()!=0) return ResponseEntity.status(result.getCode()).body(result);
    var file=result.getData();
    return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(file.fileName(),StandardCharsets.UTF_8).build().toString()).body(file.bytes());
  }
  static <T> CommonResult<T> execute(Supplier<T> action) {
    try { return CommonResult.success(action.get()); }
    catch(TechnicalDataTaskException error) { return CommonResult.error(switch(error.code()) {
      case FORBIDDEN -> 403; case TASK_NOT_FOUND,PRODUCT_NOT_FOUND -> 404; case INVALID_REQUEST -> 400; default -> 409;
    },error.getMessage()); }
    catch(IllegalArgumentException error) { return CommonResult.error(400,error.getMessage()); }
  }
}
