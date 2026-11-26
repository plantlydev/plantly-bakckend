package project.plantly.domain.company.service;

import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import project.plantly.domain.audit.AuditAction;
import project.plantly.domain.audit.AuditRecorder;
import project.plantly.domain.audit.AuditTarget;
import project.plantly.domain.company.dto.AdminCompanyFlagsRequest;
import project.plantly.domain.company.dto.CompanyCreateRequest;
import project.plantly.domain.company.dto.CompanyCreateRequest.CertificationRequest;
import project.plantly.domain.company.dto.CompanyUpdateRequest;
import project.plantly.domain.company.entity.Company;
import project.plantly.domain.company.enums.CompanyVisibility;
import project.plantly.domain.company.exception.CompanyErrorCode;
import project.plantly.domain.company.repository.CompanyMemberRepository;
import project.plantly.domain.company.repository.CompanyRepository;
import project.plantly.domain.company.repository.CompanyVerificationRepository;
import project.plantly.domain.company.search.CompanySearchDocumentWriter;
import project.plantly.global.exception.BusinessException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;

// 회사 수정 전담 서비스. 등록(CompanyService)·조회(CompanyQueryService)와 분리한 변경 경로.
// 본체 기본 정보는 부분 수정(PATCH), 컬렉션은 전체 교체(PUT)로 다룬다.
// 어떤 수정이든 mutateOwned 를 거쳐 (소유 검증 → 변경 → 검색 재동기화) 순서를 강제해 비정규화 색인을 최신화한다.
// 접근제어: 유저 경로는 소유(멤버)여야 하고, 관리자 경로는 컨트롤러 @PreAuthorize 가 담당한다(추후 추가).
@Service
@RequiredArgsConstructor
@Transactional
public class CompanyUpdateService {

    private final CompanyRepository companyRepository;
    private final CompanyMemberRepository companyMemberRepository;
    private final CompanyVerificationRepository verificationRepository;
    private final CompanyChildWriter childWriter;
    private final CompanyLinkWriter linkWriter;
    private final CompanySearchDocumentWriter searchDocumentWriter;
    // 감사 로그. 관리자·소유자 경로의 변경을 같은 트랜잭션에서 남긴다(기록이 실패하면 변경도 롤백된다).
    private final AuditRecorder auditRecorder;

    // 컬렉션 개수 한도는 요청 DTO 의 @Size(CompanyConstraints 의 개수 상한) 가 모든 회사에 똑같이 건다.
    // 서비스 계층에서 다시 검사하는 정책은 없다(등급별 차등이 폐지되어 행위자·회사 무관하게 같은 한도다).

    // ===== 기본 정보 부분 수정 =====

    public void updateBasicInfoByUser(Long companyId, Long userId, CompanyUpdateRequest request) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId,
                company -> {
                    assertVerifiedIdentityUnchanged(company, request);
                    company.updateBasicInfo(
                            request.companyName(), request.ceoName(), request.establishmentDate(),
                            request.postalCode(), request.roadAddress(), request.jibunAddress(), request.detailAddress(),
                            request.website(), request.logoUrl(), request.coverImageUrl(), request.introTitle(), request.content(),
                            request.trlLevel(), request.videoUrl(), request.leadTime(), request.asInfo(),
                            request.pricingType(), request.brandColor());
                });
    }

    // 국세청 검증을 통과한 회사는 대표자명·개업일자를 바꿀 수 없다.
    // 이걸 열어두면 인증을 통과한 뒤 두 값을 아무렇게나 바꿔놓고 "국세청 확인" 배지를 유지할 수 있다.
    // (사업자번호는 애초에 updateBasicInfo 경로에 없다 — 등록 시점 인증본이 유일한 출처)
    private void assertVerifiedIdentityUnchanged(Company company, CompanyUpdateRequest request) {
        if (!company.isBusinessVerified()) {
            return;
        }
        boolean touchesCeoName = request.ceoName() != null && !request.ceoName().equals(company.getCeoName());
        boolean touchesStartDate = request.establishmentDate() != null
                && !request.establishmentDate().equals(company.getEstablishmentDate());
        if (touchesCeoName || touchesStartDate) {
            throw new BusinessException(CompanyErrorCode.VERIFIED_FIELD_NOT_EDITABLE);
        }
    }

    // ===== 공개/비공개 전환 =====
    // 소유자 경로는 멤버 검증 후, 관리자 경로는 소유 무관으로 목표 상태를 지정한다(멱등). 둘 다 공통 실행 골격을
    // 재사용한다 — visibility 는 검색 도큐먼트에 없어 재색인이 불필요하지만(공개 필터는 company.visibility 를 실시간 참조),
    // 경로를 하나로 유지하려고 mutateOwned/mutateAsAdmin 을 그대로 태운다(도큐먼트 재생성은 멱등).

    public void changeVisibilityByUser(Long companyId, Long userId, CompanyVisibility visibility) {
        mutateOwned(AuditAction.COMPANY_VISIBILITY_CHANGE, companyId, userId, company -> company.changeVisibility(visibility));
    }

    public void changeVisibilityByAdmin(Long companyId, CompanyVisibility visibility) {
        mutateAsAdmin(AuditAction.COMPANY_VISIBILITY_CHANGE, companyId, company -> company.changeVisibility(visibility));
    }

    // ===== 소프트 삭제 / 복구 =====
    // 삭제는 소유자(자가삭제)·관리자 모두 가능하고, 복구는 관리자 전용이다 — 삭제된 회사는 소유자에게 없는 회사라
    // (목록·상세·수정·재인증 모두 404, 관리자에게만 보임) 되살리는 건 모더레이션 성격이라 관리자 경로로만 노출한다.
    // 삭제/복구 모두 명시적 방향(토글 아님)이라 멱등하다: 이미 삭제된 걸 또 삭제해도, 이미 활성인 걸 또 복구해도 같은 상태로 수렴.

    // 소유자 삭제만 삭제된 회사를 404 로 막지 않는다 — 더블클릭·재시도가 오류로 보이지 않게 소유자에게는 멱등 성공한다.
    // 소유자가 아니면 다른 소유자 경로와 같이 404 다(삭제된 회사가 있었다는 사실을 드러내지 않는다).
    public void deleteByUser(Long companyId, Long userId) {
        Company company = loadCompany(companyId);
        if (company.isDeleted()) {
            if (!isMember(companyId, userId)) {
                throw new BusinessException(CompanyErrorCode.COMPANY_NOT_FOUND);
            }
            return;
        }
        assertMember(companyId, userId);
        company.delete();
        searchDocumentWriter.write(companyId);
        // 실제로 지웠을 때만 남긴다 — 위의 멱등 성공 분기(이미 삭제됨)는 행이 없다.
        auditRecorder.record(AuditAction.COMPANY_DELETE, AuditTarget.company(companyId));
    }

    // 소유자 회원 탈퇴(WithdrawalService 전용). 소유자 삭제와 같은 회사 행 락·소유 검증 위에서, 회사에 남은 개인정보를 지운다.
    //  - 대표자명은 익명값으로 바꾸고 국세청 인증 표시를 내린 뒤 삭제한다(Company#anonymizeForOwnerWithdrawal).
    //  - 연락처는 행을 삭제한다.
    //  - 이미 삭제된 회사도 같은 처리를 받는다. 소유자가 먼저 지워 둔 회사에도 대표자명·연락처가 남아 있고, 검색 도큐먼트도
    //    (조회 때 걸러질 뿐) 옛 대표자명을 들고 있어서 재색인까지 해야 한다.
    // 관리자 복구는 막지 않는다 — 되살리면 익명 대표자명·연락처 없음·미인증 회사로 돌아온다.
    // 감사: 탈퇴 시점에 살아 있던 회사만 COMPANY_DELETE 를 남긴다(행위자 = 탈퇴 회원, 탈퇴와 같은 트랜잭션).
    // 탈퇴는 소유 연결을 지우므로 이 행이 없으면 회사 쪽에서 삭제 경위를 따라갈 수 없다. 이미 삭제돼 있던 회사는
    // 익명화만 받고 행을 남기지 않는다(삭제 행이 두 번 생기지 않게).
    public void deleteForOwnerWithdrawal(Long companyId, Long userId, String anonymizedCeoName) {
        Company company = loadCompany(companyId);
        if (!isMember(companyId, userId)) {
            throw new BusinessException(CompanyErrorCode.COMPANY_NOT_FOUND);
        }
        boolean wasLive = !company.isDeleted();
        company.anonymizeForOwnerWithdrawal(anonymizedCeoName);
        childWriter.deleteContacts(company);
        searchDocumentWriter.write(companyId);
        if (wasLive) {
            auditRecorder.record(AuditAction.COMPANY_DELETE, AuditTarget.company(companyId));
        }
    }

    public void deleteByAdmin(Long companyId) {
        mutateAsAdmin(AuditAction.COMPANY_DELETE, companyId, Company::delete);
    }

    // 복구는 활성 상태로 되돌리므로 사업자번호 활성 유니크(부분 인덱스)를 다시 지켜야 한다.
    // 삭제된 사이 같은 번호로 새 회사가 등록됐다면 복구 시 활성 2건이 되어 인덱스 위반 → 미리 친화적 에러로 막는다.
    // (복구 대상은 아직 deleted=true 라 exists...DeletedFalse 조회에 자기 자신은 안 걸린다.)
    // 사전 검사만으로는 동시성을 못 막는다 — 복구하는 순간 같은 번호의 신규 등록이 커밋되면 둘 다 검사를 통과하고, 커밋 때
    // 인덱스 위반이 raw DataIntegrityViolation(500)으로 터진다(리뷰 ⑥). 등록(CompanyService#persist)과 같은 방식으로 flush 해
    // UPDATE 를 지금 터뜨려 친화적 에러로 바꾼다. 회사 행 락은 이 경합을 막지 못한다 — 상대는 다른 행(새 회사)이다.
    // 모든 제약 위반을 BUSINESS_NUMBER_TAKEN 으로 바꾸는 전제(회사 테이블 유니크가 그 인덱스 하나)도 persist 와 같다.
    public void restoreByAdmin(Long companyId) {
        Company company = loadCompany(companyId);
        if (company.getBusinessNumber() != null
                && companyRepository.existsByBusinessNumberAndDeletedFalse(company.getBusinessNumber())) {
            throw new BusinessException(CompanyErrorCode.BUSINESS_NUMBER_TAKEN);
        }
        company.restore();
        try {
            companyRepository.flush();
        } catch (DataIntegrityViolationException e) {
            throw new BusinessException(CompanyErrorCode.BUSINESS_NUMBER_TAKEN);
        }
        searchDocumentWriter.write(companyId);
        auditRecorder.record(AuditAction.COMPANY_RESTORE, AuditTarget.company(companyId));
    }

    // ===== 컬렉션 전체 교체 =====
    // 각 메서드는 해당 컬렉션만 통째로 새 리스트로 교체한다(빈 리스트 = 전부 비우기).

    public void replaceTagsByUser(Long companyId, Long userId, List<String> tagNames) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> childWriter.replaceTags(company, tagNames));
    }

    public void replaceMaterialsByUser(Long companyId, Long userId, List<String> materialNames) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> childWriter.replaceMaterials(company, materialNames));
    }

    public void replaceEquipmentByUser(Long companyId, Long userId, List<String> equipmentNames) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> childWriter.replaceEquipment(company, equipmentNames));
    }

    public void replaceGalleryImagesByUser(Long companyId, Long userId, List<CompanyCreateRequest.ImageRequest> images) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> childWriter.replaceGalleryImages(company, images));
    }

    public void replaceContactsByUser(Long companyId, Long userId, List<CompanyCreateRequest.ContactRequest> contacts) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> childWriter.replaceContacts(company, contacts));
    }

    public void replaceReferencesByUser(Long companyId, Long userId, List<CompanyCreateRequest.ReferenceRequest> references) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> childWriter.replaceReferences(company, references));
    }

    public void replaceCategoriesByUser(Long companyId, Long userId, List<Long> categoryIds) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> linkWriter.replaceCategories(company, categoryIds));
    }

    public void replaceIndustriesByUser(Long companyId, Long userId, List<Long> industryIds) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> linkWriter.replaceIndustries(company, industryIds));
    }

    public void replaceCertificationsByUser(Long companyId, Long userId, List<CertificationRequest> certifications) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> linkWriter.replaceCertifications(company, certifications));
    }

    public void replaceCountriesByUser(Long companyId, Long userId, List<Long> countryIds) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> linkWriter.replaceCountries(company, countryIds));
    }

    public void replaceRegionsByUser(Long companyId, Long userId, List<Long> domesticRegionIds) {
        mutateOwned(AuditAction.COMPANY_UPDATE, companyId, userId, company -> linkWriter.replaceRegions(company, domesticRegionIds));
    }

    // ===== 관리자 경로 =====
    // 소유(멤버) 검증 없이 대상 회사를 로드한다(삭제/미연동 포함). 권한(ADMIN)은 컨트롤러 @PreAuthorize 가 담당한다.
    // 변경 로직·구조 불변식은 유저 경로와 완전히 동일하게 재사용한다.

    // 관리자에게도 같은 가드를 적용한다. 관리자가 값을 고쳐야 한다면 인증을 먼저 회수하고 고치면 된다 —
    // 그래야 "businessVerified=true 인 회사의 대표자명·개업일자는 국세청 검증본"이라는 불변식이 예외 없이 유지된다.
    public void updateBasicInfoByAdmin(Long companyId, CompanyUpdateRequest request) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId,
                company -> {
                    assertVerifiedIdentityUnchanged(company, request);
                    company.updateBasicInfo(
                            request.companyName(), request.ceoName(), request.establishmentDate(),
                            request.postalCode(), request.roadAddress(), request.jibunAddress(), request.detailAddress(),
                            request.website(), request.logoUrl(), request.coverImageUrl(), request.introTitle(), request.content(),
                            request.trlLevel(), request.videoUrl(), request.leadTime(), request.asInfo(),
                            request.pricingType(), request.brandColor());
                });
    }

    // ===== 사업자 인증 회수 (관리자) =====
    // 사칭 신고 등으로 인증을 되돌린다. 인증 레코드는 REVOKED 로 남겨 회수 사실과 사유를 보존하고,
    // 회사의 비정규화 플래그도 함께 내린다. 사업자번호는 지우지 않는다 — 활성 유니크로 같은 번호의
    // 재등록을 계속 막아야 하고, 어떤 번호로 인증받았었는지가 분쟁 기록으로 남아야 한다.
    // 검색 도큐먼트에 businessVerified 가 없어 재색인은 부르지 않는다(플래그 조정 경로와 같은 이유).
    // 회사 행을 비관적 락으로 잡는다 — 재인증 반영(CompanyVerificationWriter#applyReverification)도 같은 락을
    // 잡고 최종 상태를 재확인하므로, 회수가 진행 중이거나 커밋된 뒤의 재인증은 회수를 되돌리지 못한다.
    public void revokeBusinessVerificationByAdmin(Long companyId, String reason) {
        Company company = loadCompany(companyId);
        company.revokeBusinessVerification();
        verificationRepository.findByCompanyId(companyId)
                .ifPresent(verification -> verification.revoke(reason, LocalDateTime.now()));
        // 회수 사유는 감사 로그에 넣지 않는다 — 자유 입력이라 개인정보가 섞일 수 있고, 사유는 인증 레코드에 남는다.
        auditRecorder.record(AuditAction.COMPANY_VERIFICATION_REVOKE, AuditTarget.company(companyId));
    }

    public void replaceTagsByAdmin(Long companyId, List<String> tagNames) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> childWriter.replaceTags(company, tagNames));
    }

    public void replaceMaterialsByAdmin(Long companyId, List<String> materialNames) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> childWriter.replaceMaterials(company, materialNames));
    }

    public void replaceEquipmentByAdmin(Long companyId, List<String> equipmentNames) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> childWriter.replaceEquipment(company, equipmentNames));
    }

    public void replaceGalleryImagesByAdmin(Long companyId, List<CompanyCreateRequest.ImageRequest> images) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> childWriter.replaceGalleryImages(company, images));
    }

    public void replaceContactsByAdmin(Long companyId, List<CompanyCreateRequest.ContactRequest> contacts) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> childWriter.replaceContacts(company, contacts));
    }

    public void replaceReferencesByAdmin(Long companyId, List<CompanyCreateRequest.ReferenceRequest> references) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> childWriter.replaceReferences(company, references));
    }

    public void replaceCategoriesByAdmin(Long companyId, List<Long> categoryIds) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> linkWriter.replaceCategories(company, categoryIds));
    }

    public void replaceIndustriesByAdmin(Long companyId, List<Long> industryIds) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> linkWriter.replaceIndustries(company, industryIds));
    }

    public void replaceCertificationsByAdmin(Long companyId, List<CertificationRequest> certifications) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> linkWriter.replaceCertifications(company, certifications));
    }

    public void replaceCountriesByAdmin(Long companyId, List<Long> countryIds) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> linkWriter.replaceCountries(company, countryIds));
    }

    public void replaceRegionsByAdmin(Long companyId, List<Long> domesticRegionIds) {
        mutateAsAdmin(AuditAction.COMPANY_UPDATE, companyId, company -> linkWriter.replaceRegions(company, domesticRegionIds));
    }

    // ===== 관리자 운영 플래그 조정 (인증/추천/스팟라이트) =====
    // sparse: null 필드는 미변경, 값이 오면 그 상태로 설정(멱등). 소유 무관(권한은 컨트롤러 @PreAuthorize).
    // 검색 도큐먼트엔 이 셋이 없고 정렬은 company 원본을 실시간 참조하므로 재동기화(write) 를 부르지 않는다 —
    // 컬렉션 교체 경로(mutateAsAdmin)와 달리 검색 색인을 건드릴 이유가 없다.
    public void changeFlagsByAdmin(Long companyId, AdminCompanyFlagsRequest request) {
        Company company = loadCompany(companyId);
        if (request.verified() != null) {
            company.changeVerified(request.verified());
        }
        if (request.featured() != null) {
            company.changeFeatured(request.featured());
        }
        if (request.spotlight() != null) {
            company.changeSpotlight(request.spotlight());
        }
        // 세 필드가 전부 null 이어도 커밋된 요청이라 1행 남긴다(SUCCESS = 커밋. 실제 변경 여부는 보지 않는다).
        auditRecorder.record(AuditAction.COMPANY_FLAGS_CHANGE, AuditTarget.company(companyId));
    }

    // ===== 공통 실행 골격 =====

    // 소유(멤버) 검증 → 변경 적용 → 검색 도큐먼트 재동기화 → 감사 기록. 소유자 경로의 모든 수정(본체·컬렉션·공개 설정)이 쓴다.
    // (검색 색인 대상이 아닌 컬렉션까지 매번 재동기화하지만, 도큐먼트 재생성은 멱등이라 정합성 우선으로 일괄 호출한다)
    // action 은 mutateAsAdmin 과 같이 필수 인자다 — 새 소유자 수정 경로가 감사 기록을 빠뜨리면 컴파일되지 않는다.
    private void mutateOwned(AuditAction action, Long companyId, Long userId, Consumer<Company> mutation) {
        Company company = loadOwnedCompany(companyId, userId);
        mutation.accept(company);
        searchDocumentWriter.write(companyId);
        auditRecorder.record(action, AuditTarget.company(companyId));
    }

    // 관리자 경로: 소유 검증 없이 로드 → 변경 → 재동기화 → 감사 기록. (getForAdmin 과 동일하게 상태 무관 로드)
    // action 은 필수 인자다 — 새 관리자 수정 경로가 감사 기록을 빠뜨리면 컴파일되지 않는다.
    // 기록은 맨 마지막이라 앞 단계에서 실패하면 행이 없고, 기록이 실패하면 변경도 같이 롤백된다.
    private void mutateAsAdmin(AuditAction action, Long companyId, Consumer<Company> mutation) {
        Company company = loadCompany(companyId);
        mutation.accept(company);
        searchDocumentWriter.write(companyId);
        auditRecorder.record(action, AuditTarget.company(companyId));
    }

    // 소유(멤버) 검증까지 통과한 회사를 로드한다. (getOwnerView 와 동일 정책)
    // 삭제된 회사는 소유자에게 없는 회사라 멤버 여부와 무관하게 404 다. 회사 행 락 아래에서 보므로, 앞선 삭제가
    // 커밋된 뒤 락을 얻은 수정은 그 삭제를 보고 거절된다.
    private Company loadOwnedCompany(Long companyId, Long userId) {
        Company company = loadCompany(companyId);
        if (company.isDeleted()) {
            throw new BusinessException(CompanyErrorCode.COMPANY_NOT_FOUND);
        }
        assertMember(companyId, userId);
        return company;
    }

    private void assertMember(Long companyId, Long userId) {
        if (!isMember(companyId, userId)) {
            throw new BusinessException(CompanyErrorCode.COMPANY_ACCESS_DENIED);
        }
    }

    private boolean isMember(Long companyId, Long userId) {
        return companyMemberRepository.existsByCompanyIdAndUserId(companyId, userId);
    }

    // 모든 수정 경로(소유자·관리자 수정, 플래그, 삭제·복구, 컬렉션 교체)의 회사 로드. 회사 행을 비관적 락으로 잡는다.
    // Company 엔티티는 @Version·@DynamicUpdate 가 없어 dirty checking 이 모든 컬럼을 다시 쓴다. 락 없이 읽으면
    // 커밋 전에 다른 트랜잭션이 커밋한 변경(관리자 인증 회수·플래그, 재인증 검증값)을 읽어 둔 옛 값으로 덮는다
    // (CompanyUpdateLostUpdateConcurrencyTest 가 재현한다). 락으로 같은 회사의 쓰기를 차례로 세우면 나중 쪽이
    // 앞선 커밋 결과 위에서 시작한다. 재인증 반영·인증 회수도 같은 락을 잡는다.
    // 컬렉션 교체도 이 락 아래에서 돌아 같은 컬렉션의 동시 PUT 이 겹치지 않는다(리뷰 ④).
    private Company loadCompany(Long companyId) {
        return companyRepository.findByIdForUpdate(companyId)
                .orElseThrow(() -> new BusinessException(CompanyErrorCode.COMPANY_NOT_FOUND));
    }
}
