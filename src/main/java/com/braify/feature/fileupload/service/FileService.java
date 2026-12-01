package com.braify.feature.fileupload.service;

import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.cloudconfig.model.OrgCloudConfig;
import com.braify.feature.fileupload.cloud.StorageConfigResolver;
import com.braify.feature.fileupload.dto.FileDownloadResponse;
import com.braify.feature.fileupload.dto.FileListResponse;
import com.braify.feature.fileupload.dto.FileMetadataRequest;
import com.braify.feature.fileupload.dto.FileUploadResponse;
import com.braify.feature.fileupload.dto.OrgStorageStat;
import com.braify.feature.fileupload.model.OrgFile;
import com.braify.feature.fileupload.repository.OrgFileRepository;
import com.braify.feature.fileupload.repository.OrgFileUsageRepository;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.storage.model.StoragePurpose;
import com.braify.feature.storage.model.StoredFile;
import com.braify.feature.storage.service.StorageService;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.quota.exception.QuotaExceededException;
import com.braify.feature.quota.model.OrgQuotaConfig;
import com.braify.feature.quota.service.QuotaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Core service for file upload / download / management.
 *
 * <h3>Flow — Upload</h3>
 * <ol>
 *   <li>Verify the org has cloud config (throw {@code "Cloud setup not exists"} otherwise).</li>
 *   <li>Validate file type against {@code allowedFileTypes} and size against {@code maxUploadSizeMb}.</li>
 *   <li>Check monthly document quota and storage quota.</li>
 *   <li>Decrypt org credentials, build cloud-specific upload request.</li>
 *   <li>Upload bytes to cloud via {@link CloudUploaderFactory}.</li>
 *   <li>Persist metadata in {@link OrgFileRepository}.</li>
 *   <li>Increment quota counters (docs + storage).</li>
 *   <li>Write audit log.</li>
 * </ol>
 *
 * <h3>Flow — Download</h3>
 * <ol>
 *   <li>Verify org ownership of the file (org isolation).</li>
 *   <li>Verify cloud config exists.</li>
 *   <li>Generate pre-signed URL via the appropriate cloud provider.</li>
 *   <li>Increment download counter.</li>
 *   <li>Write audit log.</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileService {

    private static final String CLOUD_NOT_CONFIGURED = "Cloud setup not exists";

    private final OrganizationRepository orgRepository;
    private final com.braify.feature.events.EventPublisher eventPublisher;
    private final OrgFileRepository      fileRepository;
    private final QuotaService           quotaService;
    private final AuditLogService        auditLogService;
    private final FileIdGenerator        fileIdGenerator;
    private final StorageConfigResolver  storageResolver;
    private final StorageService         storageService;
    private final OrgFileUsageRepository fileUsageRepository;
    private final MongoTemplate          mongoTemplate;

    // ── Upload ────────────────────────────────────────────────────────────────

    /**
     * Uploads a file to the org's configured cloud storage.
     *
     * @param orgId       target organisation ID
     * @param file        multipart file from the request
     * @param meta        optional metadata (folder, type, description, tags)
     * @param uploader    identity string of the caller, e.g. email or "api-key:AKIAXXXX"
     * @param createdById userId of the AppUser performing the upload; null for API-key uploads
     * @return persisted file metadata
     */
    public FileUploadResponse upload(String orgId,
                                     MultipartFile file,
                                     FileMetadataRequest meta,
                                     String uploader,
                                     String createdById) {
        Organization org = requireOrg(orgId);
        OrgCloudConfig cfg = requireCloudConfig(org);   // own bucket, else managed storage

        // ── Validate file ─────────────────────────────────────────────────────
        validateFile(file, cfg);

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (Exception e) {
            throw new RuntimeException("Failed to read file bytes: " + e.getMessage(), e);
        }
        return store(org, cfg, bytes, file.getOriginalFilename(), file.getContentType(),
                meta, uploader, createdById);
    }

    /**
     * Stores a file Braify generated itself (e.g. a bulk-PDF ZIP) in the org's Files.
     * Unlike {@link #upload}, it skips the org's upload type / size allow-list; storage quota still applies.
     */
    public FileUploadResponse storeGenerated(String orgId, byte[] bytes, String filename, String contentType,
                                             FileMetadataRequest meta, String uploader, String createdById) {
        Organization org = requireOrg(orgId);
        OrgCloudConfig cfg = requireCloudConfig(org);
        return store(org, cfg, bytes, filename, contentType, meta, uploader, createdById);
    }

    private FileUploadResponse store(Organization org, OrgCloudConfig cfg, byte[] bytes,
                                     String originalFilename, String contentType,
                                     FileMetadataRequest meta, String uploader, String createdById) {
        String orgId = org.getId();
        long   fileSizeBytes = bytes.length;
        double fileSizeMb    = Math.round((fileSizeBytes / (1024.0 * 1024.0)) * 1000.0) / 1000.0;

        // ── Quota: files count toward storage only (not the monthly documents allowance) ──
        checkStorageQuota(orgId, fileSizeMb);

        // ── Store the bytes (StorageService picks the bucket and key) ─────────────
        String fileId = fileIdGenerator.next();
        StoredFile stored = storageService.store(orgId, StoragePurpose.LIBRARY_FILE, bytes, originalFilename,
                contentType, createdById != null ? createdById : uploader, "org-file:" + fileId);

        // ── Persist metadata ──────────────────────────────────────────────────
        OrgFile orgFile = OrgFile.builder()
                .fileId(fileId)
                .organizationId(orgId)
                .uploadedBy(uploader)
                .createdBy(createdById)
                .originalFilename(originalFilename)
                .storedFileId(stored.getId())
                .cloudProvider(OrgFile.CloudProvider.valueOf(stored.getProvider()))
                .contentType(contentType)
                .fileSizeBytes(fileSizeBytes)
                .fileSizeMb(fileSizeMb)
                .folder(meta != null ? meta.getFolder() : null)
                .documentType(parseDocumentType(meta != null ? meta.getDocumentType() : null))
                .documentExpiryDate(meta != null ? meta.getDocumentExpiryDate() : null)
                .description(meta != null ? meta.getDescription() : null)
                .tags(meta != null ? meta.getTags() : null)
                .status(OrgFile.FileStatus.ACTIVE)
                .build();

        OrgFile saved = fileRepository.save(orgFile);
        eventPublisher.publish(com.braify.feature.events.PlatformEvent.of(
                com.braify.feature.events.PlatformEventTypes.FILE_UPLOADED, orgId, createdById,
                "Uploaded " + saved.getOriginalFilename(), "/files",
                java.util.Map.of("fileId", saved.getFileId(),
                        "filename", saved.getOriginalFilename() != null ? saved.getOriginalFilename() : "",
                        "sizeBytes", fileSizeBytes,
                        "uploadedBy", uploader != null ? uploader : "")));

        // ── Increment storage quota ───────────────────────────────────────────
        quotaService.incrementStorage(orgId, fileSizeMb);

        // ── Audit log ─────────────────────────────────────────────────────────
        auditLogService.log(
                orgId, org.getName(),
                AuditLog.Action.CREATED, AuditLog.ResourceType.DOCUMENT,
                1,
                Map.of("action",   "FILE_UPLOADED",
                       "fileId",   fileId,
                       "filename", originalFilename != null ? originalFilename : "",
                       "sizeMb",   String.valueOf(fileSizeMb),
                       "cloud",    stored.getProvider()),
                uploader,
                orgId
        );

        log.info("File uploaded: org={} fileId={} filename={} size={}MB cloud={}",
                orgId, fileId, originalFilename, fileSizeMb, stored.getProvider());

        return FileUploadResponse.from(saved);
    }

    /**
     * Backward-compatible overload — createdById defaults to null.
     * Used by API-key callers where no AppUser identity is available.
     */
    public FileUploadResponse upload(String orgId,
                                     MultipartFile file,
                                     FileMetadataRequest meta,
                                     String uploader) {
        return upload(orgId, file, meta, uploader, null);
    }

    // ── Download ──────────────────────────────────────────────────────────────

    /**
     * Generates a pre-signed download URL for a file owned by {@code orgId}.
     *
     * @param orgId    the requesting organisation (enforces org isolation)
     * @param fileId   human-readable file ID (e.g. {@code F2026052000000001})
     * @param requester identity string of the caller
     * @return pre-signed URL and expiry metadata
     */
    public FileDownloadResponse download(String orgId, String fileId, String requester) {
        OrgFile file = requireFile(orgId, fileId);

        Organization org = requireOrg(orgId);
        if (!storageResolver.isAvailable(org)) throw new RuntimeException(CLOUD_NOT_CONFIGURED);
        StorageService.PresignedUrl url = storageService.presignedUrl(file.getStoredFileId() != null
                ? storageService.get(file.getStoredFileId())
                : StoredFile.builder().organizationId(orgId).bucket(file.getBucket())     // LEGACY pre-StoredFile file
                        .storageKey(file.getStorageKey()).build());
        String presignedUrl = url.url();
        int    ttlSeconds   = url.expiresInSeconds();

        // Increment download counter (non-atomic, best-effort)
        file.setDownloadCount(file.getDownloadCount() + 1);
        fileRepository.save(file);

        // Audit log
        auditLogService.log(
                orgId, org.getName(),
                AuditLog.Action.READ, AuditLog.ResourceType.DOCUMENT,
                0,
                Map.of("action", "FILE_DOWNLOADED",
                       "fileId", fileId,
                       "filename", file.getOriginalFilename() != null ? file.getOriginalFilename() : ""),
                requester,
                orgId
        );

        log.info("Download URL generated: org={} fileId={} ttl={}s", orgId, fileId, ttlSeconds);

        return FileDownloadResponse.builder()
                .fileId(fileId)
                .originalFilename(file.getOriginalFilename())
                .downloadUrl(presignedUrl)
                .expiresInSeconds(ttlSeconds)
                .expiresAt(LocalDateTime.now().plusSeconds(ttlSeconds))
                .build();
    }

    // ── List / Dashboard ──────────────────────────────────────────────────────

    /**
     * Returns a paginated list of files for the org dashboard.
     *
     * @param orgId        the org to list files for
     * @param page         0-based page number
     * @param size         page size (capped at 100)
     * @param documentType optional filter by document type
     * @param status       optional filter by file status ("ACTIVE", "ARCHIVED", "DELETED")
     * @param keyword      optional full-text search against name, description, and tags
     * @param sortBy       field to sort by (default: {@code createdAt})
     * @param sortDir      sort direction ("ASC" or "DESC", default: "DESC")
     */
    /** Columns the file list may be sorted by. */
    private static final java.util.Set<String> SORTABLE =
            java.util.Set.of("createdAt", "originalFilename", "fileSizeBytes", "fileSizeMb", "documentType", "status", "updatedAt");

    public FileListResponse listFiles(String orgId,
                                      int page,
                                      int size,
                                      String documentType,
                                      String status,
                                      String keyword,
                                      String sortBy,
                                      String sortDir) {
        int   cappedSize  = Math.min(Math.max(size, 1), 100);
        String sortField  = SORTABLE.contains(sortBy) ? sortBy : "createdAt";
        Sort  sort        = Sort.by("DESC".equalsIgnoreCase(sortDir) ? Sort.Direction.DESC : Sort.Direction.ASC, sortField);
        Pageable pageable = PageRequest.of(Math.max(page, 0), cappedSize, sort);

        // One query with every filter combined (keyword, type and status used to be either/or, so
        // e.g. a search silently ignored the type and status picked in the UI).
        Criteria c = Criteria.where("organizationId").is(orgId);
        OrgFile.FileStatus fs = status != null && !status.isBlank() ? parseFileStatus(status) : null;
        c = fs != null && fs != OrgFile.FileStatus.DELETED ? c.and("status").is(fs) : c.and("status").ne(OrgFile.FileStatus.DELETED);
        OrgFile.DocumentType dt = documentType != null && !documentType.isBlank() ? parseDocumentType(documentType) : null;
        if (dt != null) c = c.and("documentType").is(dt);
        if (keyword != null && !keyword.isBlank()) {
            // Literal match — characters like "(" used to break the regex (500).
            String rx = java.util.regex.Pattern.quote(keyword.trim());
            c = new Criteria().andOperator(c, new Criteria().orOperator(
                    Criteria.where("originalFilename").regex(rx, "i"),
                    Criteria.where("description").regex(rx, "i"),
                    Criteria.where("tags").regex(rx, "i")));
        }
        Query q = Query.query(c);
        long total = mongoTemplate.count(q, OrgFile.class);
        List<OrgFile> rows = mongoTemplate.find(Query.of(q).with(pageable), OrgFile.class);
        Page<OrgFile> resultPage = new org.springframework.data.domain.PageImpl<>(rows, pageable, total);

        List<FileUploadResponse> items = resultPage.getContent()
                .stream()
                .map(FileUploadResponse::from)
                .toList();

        // Dashboard totals
        long   totalActive    = fileRepository.countByOrganizationIdAndStatus(orgId, OrgFile.FileStatus.ACTIVE);
        double totalStorageMb = fileUsageRepository.sumActiveMb(orgId);   // $group/$sum in Mongo

        return FileListResponse.builder()
                .files(items)
                .totalElements(resultPage.getTotalElements())
                .totalPages(resultPage.getTotalPages())
                .currentPage(resultPage.getNumber())
                .pageSize(resultPage.getSize())
                .last(resultPage.isLast())
                .totalActiveFiles(totalActive)
                .totalStorageMb(Math.round(totalStorageMb * 1000.0) / 1000.0)
                .build();
    }

    // ── Platform Admin — cross-org list ──────────────────────────────────────

    /**
     * Lists files across ALL organisations for the Platform Admin dashboard.
     *
     * @param filterOrgId  optional — when set, restricts results to that single org
     * @param documentType optional document type filter
     * @param status       optional file status filter
     * @param keyword      optional keyword search (filename / description / tags)
     * @param sortBy       field to sort by
     * @param sortDir      "ASC" or "DESC"
     */
    public FileListResponse listAllFiles(int page,
                                         int size,
                                         String filterOrgId,
                                         String documentType,
                                         String status,
                                         String keyword,
                                         String sortBy,
                                         String sortDir) {
        int      cappedSize = Math.min(size, 100);
        Sort     sort       = Sort.by("DESC".equalsIgnoreCase(sortDir) ? Sort.Direction.DESC : Sort.Direction.ASC,
                                      sortBy != null ? sortBy : "createdAt");
        Pageable pageable   = PageRequest.of(page, cappedSize, sort);

        Page<OrgFile> resultPage;

        // If a specific org is selected, delegate to the existing org-scoped queries
        if (filterOrgId != null && !filterOrgId.isBlank()) {
            return listFiles(filterOrgId, page, size, documentType, status, keyword, sortBy, sortDir);
        }

        // Cross-org queries
        if (keyword != null && !keyword.isBlank()) {
            resultPage = fileRepository.searchAllOrganizations(keyword.trim(), pageable);
        } else if (documentType != null && !documentType.isBlank()) {
            OrgFile.DocumentType dt = parseDocumentType(documentType);
            resultPage = (dt != null)
                    ? fileRepository.findByDocumentTypeAndStatusNot(dt, OrgFile.FileStatus.DELETED, pageable)
                    : fileRepository.findByStatusNot(OrgFile.FileStatus.DELETED, pageable);
        } else if (status != null && !status.isBlank()) {
            OrgFile.FileStatus fs = parseFileStatus(status);
            resultPage = (fs != null)
                    ? fileRepository.findByStatus(fs, pageable)
                    : fileRepository.findByStatusNot(OrgFile.FileStatus.DELETED, pageable);
        } else {
            resultPage = fileRepository.findByStatusNot(OrgFile.FileStatus.DELETED, pageable);
        }

        List<FileUploadResponse> items = resultPage.getContent().stream()
                .map(FileUploadResponse::from)
                .toList();

        // ── Cross-org totals ──────────────────────────────────────────────────
        long totalActive = fileRepository.countByStatus(OrgFile.FileStatus.ACTIVE);

        // ── Per-org storage stats ─────────────────────────────────────────────
        // One $group by organizationId in Mongo: { orgId -> {count, storageMb} }
        Map<String, OrgFileUsageRepository.Usage> orgAgg = fileUsageRepository.activeUsageByOrg();

        // Resolve org names — name-only projection (no branding/config payloads)
        Map<String, String> orgNames = new HashMap<>();
        List<String> orgIds = orgAgg.keySet().stream().filter(java.util.Objects::nonNull).toList();
        if (!orgIds.isEmpty()) {
            Query nameQuery = new Query(Criteria.where("_id").in(orgIds));
            nameQuery.fields().include("name");
            mongoTemplate.find(nameQuery, Organization.class)
                    .forEach(o -> orgNames.put(o.getId(), o.getName()));
        }

        List<OrgStorageStat> orgStats = orgAgg.entrySet().stream()
                .map(e -> OrgStorageStat.builder()
                        .orgId(e.getKey())
                        .orgName(orgNames.getOrDefault(e.getKey(), e.getKey()))
                        .fileCount(e.getValue().count())
                        .storageMb(Math.round(e.getValue().totalMb() * 1000.0) / 1000.0)
                        .build())
                .sorted(Comparator.comparingDouble(OrgStorageStat::getStorageMb).reversed())
                .collect(Collectors.toList());

        double totalStorageMb = orgStats.stream().mapToDouble(OrgStorageStat::getStorageMb).sum();

        return FileListResponse.builder()
                .files(items)
                .totalElements(resultPage.getTotalElements())
                .totalPages(resultPage.getTotalPages())
                .currentPage(resultPage.getNumber())
                .pageSize(resultPage.getSize())
                .last(resultPage.isLast())
                .totalActiveFiles(totalActive)
                .totalStorageMb(Math.round(totalStorageMb * 1000.0) / 1000.0)
                .orgStats(orgStats)
                .build();
    }

    // ── Get single file metadata ──────────────────────────────────────────────

    public FileUploadResponse getFile(String orgId, String fileId) {
        return FileUploadResponse.from(requireFile(orgId, fileId));
    }

    // ── Soft delete ───────────────────────────────────────────────────────────

    /**
     * Soft-deletes a file (marks it {@code DELETED}).
     * The object is NOT removed from cloud storage — use a cloud lifecycle policy
     * or a scheduled cleanup job for that.
     */
    public void deleteFile(String orgId, String fileId, String deletedBy) {
        OrgFile file = requireFile(orgId, fileId);
        Organization org = requireOrg(orgId);

        file.setStatus(OrgFile.FileStatus.DELETED);
        file.setDeletedAt(LocalDateTime.now());
        fileRepository.save(file);

        auditLogService.log(
                orgId, org.getName(),
                AuditLog.Action.DELETED, AuditLog.ResourceType.DOCUMENT,
                0,
                Map.of("action",   "FILE_DELETED",
                       "fileId",   fileId,
                       "filename", file.getOriginalFilename() != null ? file.getOriginalFilename() : ""),
                deletedBy,
                orgId
        );

        log.info("File soft-deleted: org={} fileId={} by={}", orgId, fileId, deletedBy);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Organization requireOrg(String orgId) {
        return orgRepository.findById(orgId)
                .orElseThrow(() -> new RuntimeException("Organization not found: " + orgId));
    }

    /** Config for new uploads: the org's own bucket, else managed (platform) storage. */
    private OrgCloudConfig requireCloudConfig(Organization org) {
        OrgCloudConfig own = org.getCloudConfig();
        if (own != null && own.getCloud() != null && !StorageConfigResolver.hasOwnStorage(org)) {
            return own;   // pre-existing behaviour for a partially configured own bucket
        }
        if (!storageResolver.isAvailable(org)) {
            throw new RuntimeException(CLOUD_NOT_CONFIGURED);
        }
        return storageResolver.forWrite(org);
    }

    private OrgFile requireFile(String orgId, String fileId) {
        return fileRepository.findByFileIdAndOrganizationId(fileId, orgId)
                .orElseThrow(() -> new RuntimeException(
                        "File not found: " + fileId + " (org: " + orgId + ")"));
    }

    private void validateFile(MultipartFile file, OrgCloudConfig cfg) {
        if (file == null || file.isEmpty()) {
            throw new RuntimeException("File must not be empty");
        }

        // Check allowed file types
        List<String> allowed = cfg.getAllowedFileTypes();
        if (allowed != null && !allowed.isEmpty()) {
            String originalFilename = file.getOriginalFilename();
            String extension = originalFilename != null && originalFilename.contains(".")
                    ? originalFilename.substring(originalFilename.lastIndexOf('.') + 1).toLowerCase()
                    : "";
            if (!allowed.contains(extension)) {
                throw new RuntimeException(
                        "File type '" + extension + "' is not allowed. " +
                        "Allowed types: " + String.join(", ", allowed));
            }
        }

        // Check file size
        if (cfg.getMaxUploadSizeMb() != null && cfg.getMaxUploadSizeMb() > 0) {
            double fileMb = file.getSize() / (1024.0 * 1024.0);
            if (fileMb > cfg.getMaxUploadSizeMb()) {
                throw new RuntimeException(
                        String.format("File size %.2f MB exceeds the maximum allowed size of %d MB",
                                fileMb, cfg.getMaxUploadSizeMb()));
            }
        }
    }

    private void checkStorageQuota(String orgId, double additionalMb) {
        OrgQuotaConfig quotaCfg = quotaService.getConfig(orgId);
        long maxMb = QuotaService.storageCeilingMb(quotaCfg);   // allowance, or the overage cap on Team / Business
        if (maxMb == -1) return; // unlimited

        double usedMb = fileUsageRepository.sumActiveMb(orgId);   // $group/$sum in Mongo

        if (usedMb + additionalMb > maxMb) {
            throw new QuotaExceededException("Storage", maxMb, (long) (usedMb + additionalMb));
        }
    }




    private OrgFile.DocumentType parseDocumentType(String value) {
        if (value == null || value.isBlank()) return OrgFile.DocumentType.OTHER;
        try {
            return OrgFile.DocumentType.valueOf(value.toUpperCase());
        } catch (IllegalArgumentException e) {
            return OrgFile.DocumentType.OTHER;
        }
    }

    private OrgFile.FileStatus parseFileStatus(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return OrgFile.FileStatus.valueOf(value.toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

}
