CREATE TABLE lp_quote_month_close (
  id BIGINT PRIMARY KEY AUTO_INCREMENT,
  period_month CHAR(7) NOT NULL,
  revoked_at DATETIME(6),
  active_period_month CHAR(7) GENERATED ALWAYS AS
    (CASE WHEN revoked_at IS NULL THEN period_month END) STORED UNIQUE
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE lp_quote_month_close_item (
  close_id BIGINT NOT NULL,
  oa_form_item_id BIGINT NOT NULL,
  oa_no VARCHAR(128) NOT NULL,
  cost_version_id BIGINT NOT NULL,
  PRIMARY KEY (close_id, oa_form_item_id)
) DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
