-- FK 컬럼 인덱스 보완.
--
-- PostgreSQL 은 FK 를 만들어도 참조하는 쪽 컬럼에 인덱스를 만들지 않는다. 아래 8개 FK 는 그 컬럼을 첫 컬럼으로 쓰는
-- 전체 인덱스가 없어서, 부모 행 삭제 때의 FK 검사와 company_id 로 자식을 읽거나 지우는 조회가 테이블 전체를 훑는다.
-- 부분 인덱스(ux_company_certification_master/custom, ux_company_contact_representative,
-- ux_company_project_reference_representative)는 조건에 맞는 행만 담고 있어 이 용도로 쓰이지 않는다.
-- 기존 부분 유니크·복합 인덱스는 그대로 둔다.
--
-- 이미 충분한 FK(새 인덱스 불필요): company_category/country/domestic_region/industry 의 company_id(복합 유니크의 첫 컬럼),
-- company_equipment/material/tag 의 company_id(이름 유니크 식 인덱스의 첫 컬럼), company_certification.certification_id·
-- company_industry.industry_id(패싯 인덱스의 첫 컬럼).
--
-- CONCURRENTLY 를 쓰지 않는 이유: Flyway 는 마이그레이션을 트랜잭션 안에서 실행하고, CONCURRENTLY 는 트랜잭션 안에서
-- 실행할 수 없다. 이 마이그레이션은 첫 운영 배포(빈 DB) 전에 들어가므로 잠금 시간이 문제 되지 않는다.
-- 데이터가 쌓인 운영 테이블에 인덱스를 추가할 때는 CREATE INDEX CONCURRENTLY 를 쓰고, 그 스크립트만
-- 트랜잭션 밖에서 실행하도록 설정한다(Flyway 스크립트 설정 executeInTransaction=false).

-- 기업 쪽: 상세 조회, 컬렉션 교체(PUT)의 일괄 삭제, 레퍼런스 삭제 때의 FK 검사
CREATE INDEX ix_company_image_company_id ON public.company_image USING btree (company_id);
CREATE INDEX ix_company_image_project_reference_id ON public.company_image USING btree (project_reference_id);
CREATE INDEX ix_company_certification_company_id ON public.company_certification USING btree (company_id);
CREATE INDEX ix_company_contact_company_id ON public.company_contact USING btree (company_id);
CREATE INDEX ix_company_project_reference_company_id ON public.company_project_reference USING btree (company_id);

-- 참조 데이터 쪽: 카테고리·국가·지역 행을 지울 때의 FK 검사
CREATE INDEX ix_company_category_category_id ON public.company_category USING btree (category_id);
CREATE INDEX ix_company_country_country_id ON public.company_country USING btree (country_id);
CREATE INDEX ix_company_domestic_region_domestic_region_id ON public.company_domestic_region USING btree (domestic_region_id);
