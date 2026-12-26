-- eezo migration 3
-- add_product_version
-- fingerprint: 055673761ec8a28e
-- GENERATED. Do not edit; change the model and re-freeze.

alter table "product" add column "version" bigint not null default 1;
