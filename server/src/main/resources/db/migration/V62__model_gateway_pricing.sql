-- B1→A5：项目网关按量单价，以及签发租约时冻结的单价。单价为空表示未定价，费用不估算。
-- 价格单位：每百万 token 的金额（DECIMAL，不用浮点）；币种 ISO 4217。三列同时为空或同时非空：应用层校验，CHECK 兜底。
ALTER TABLE project_model_gateways
    ADD COLUMN input_price_per_million DECIMAL(18,6) NULL COMMENT '每百万输入 token 单价；NULL 为未定价';
ALTER TABLE project_model_gateways
    ADD COLUMN output_price_per_million DECIMAL(18,6) NULL COMMENT '每百万输出 token 单价；NULL 为未定价';
ALTER TABLE project_model_gateways
    ADD COLUMN price_currency VARCHAR(8) NULL COMMENT '单价币种，ISO 4217；NULL 为未定价';
ALTER TABLE project_model_leases
    ADD COLUMN input_price_per_million DECIMAL(18,6) NULL COMMENT '签发时冻结的每百万输入 token 单价';
ALTER TABLE project_model_leases
    ADD COLUMN output_price_per_million DECIMAL(18,6) NULL COMMENT '签发时冻结的每百万输出 token 单价';
ALTER TABLE project_model_leases
    ADD COLUMN price_currency VARCHAR(8) NULL COMMENT '签发时冻结的单价币种';
ALTER TABLE project_model_gateways
    ADD CONSTRAINT chk_project_model_gateways_pricing CHECK (
        (input_price_per_million IS NULL AND output_price_per_million IS NULL AND price_currency IS NULL)
        OR (input_price_per_million >= 0 AND output_price_per_million >= 0 AND price_currency IS NOT NULL));
ALTER TABLE project_model_leases
    ADD CONSTRAINT chk_project_model_leases_pricing CHECK (
        (input_price_per_million IS NULL AND output_price_per_million IS NULL AND price_currency IS NULL)
        OR (input_price_per_million >= 0 AND output_price_per_million >= 0 AND price_currency IS NOT NULL));
