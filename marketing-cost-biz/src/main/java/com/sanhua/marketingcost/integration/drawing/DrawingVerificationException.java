package com.sanhua.marketingcost.integration.drawing;

/** 保留具体失败类别与 HTTP 原始响应；异常文字不回显可能包含签名链接的正文。 */
public class DrawingVerificationException extends RuntimeException {
  public enum Code { NOT_CONFIGURED, HTTP_ERROR, TIMEOUT, INTERRUPTED, TRANSPORT_ERROR, INVALID_RESPONSE }
  private final Code code;
  private final Integer httpStatus;
  private final String responseBody;

  public DrawingVerificationException(Code code, String message, Integer httpStatus,
      String responseBody, Throwable cause) {
    super(message, cause);
    this.code = code;
    this.httpStatus = httpStatus;
    this.responseBody = responseBody;
  }

  /** 网关的 404、错误页面或自由文本不能作为允许手工补 BOM 的依据。 */
  public boolean drawingNotFound(com.fasterxml.jackson.databind.ObjectMapper json) {
    if (code != Code.HTTP_ERROR || !Integer.valueOf(404).equals(httpStatus) || responseBody == null) return false;
    try {
      var root = json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .readTree(responseBody);
      return root != null && (missingCode(root) || missingCode(root.path("detail"))
          || missingCode(root.path("error")) || missingCode(root.path("data")));
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
      return false;
    }
  }

  private static boolean missingCode(com.fasterxml.jackson.databind.JsonNode node) {
    if (node.isTextual()) return "plmNotFound".equals(node.textValue());
    if (!node.isObject()) return false;
    if (node.path("plmNotFound").isBoolean() && node.path("plmNotFound").booleanValue()) return true;
    for (String key : java.util.List.of("code", "errorCode", "error_code", "error", "type", "status")) {
      if ("plmNotFound".equals(node.path(key).textValue())) return true;
    }
    return false;
  }

  public Code getCode() { return code; }
  public Integer getHttpStatus() { return httpStatus; }
  public String getResponseBody() { return responseBody; }
}
