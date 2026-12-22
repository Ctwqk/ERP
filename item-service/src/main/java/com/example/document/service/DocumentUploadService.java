package com.example.document.service;

import com.example.common.events.DocumentUploadEvent;
import com.example.document.domain.Document;
import com.example.document.domain.Document.Classification;
import com.example.document.domain.Document.DocType;
import com.example.document.domain.Document.Encryption;
import com.example.document.domain.Document.Status;
import com.example.document.domain.DocumentLink;
import com.example.document.domain.DocumentLink.LinkType;
import com.example.document.domain.DocumentLink.Purpose;
import com.example.document.dto.CompleteUploadRequest;
import com.example.document.dto.CompleteUploadResponse;
import com.example.document.dto.InitUploadRequest;
import com.example.document.dto.InitUploadResponse;
import com.example.document.rabbitmq.DocumentEventPublisher;
import com.example.document.repository.DocumentLinkRepository;
import com.example.document.repository.DocumentRepository;
import com.example.item.repository.ItemRepository;
import com.example.order.repository.OrderRepository;
import com.example.order.utils.ReadXlsx;
import io.minio.StatObjectResponse;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/**
 * Two-step direct-to-storage upload: {@link #init} registers a DRAFT document and hands out a presigned PUT URL, the
 * client uploads the bytes straight to MinIO, then {@link #complete} verifies the object, approves the document and
 * publishes a {@link DocumentUploadEvent}.
 *
 * <p>The PUT URL does not limit the size and can be used again until it expires, so it only ever points to a staging
 * key. {@link #complete} copies exactly the object it verified to a new sealed key, which is written once and for which
 * no PUT URL exists. An approved document refers to the sealed key only.
 */
@Service
public class DocumentUploadService {

    static final long MAX_SIZE_BYTES = 100L * 1024 * 1024;
    /** ORDER documents are parsed in memory by the order import, so they get a much lower limit. */
    static final long MAX_ORDER_SIZE_BYTES = ReadXlsx.MAX_FILE_BYTES;
    static final int UPLOAD_URL_SECONDS = 10 * 60;
    static final String SEALED_PREFIX = "sealed/";

    private final DocumentStorage storage;
    private final DocumentRepository docRepo;
    private final DocumentLinkRepository docLinkRepo;
    private final ItemRepository itemRepo;
    private final OrderRepository orderRepo;
    private final DocumentEventPublisher documentEventPublisher;

    public DocumentUploadService(DocumentStorage storage, DocumentRepository docRepo,
            DocumentLinkRepository docLinkRepo, ItemRepository itemRepo, OrderRepository orderRepo,
            DocumentEventPublisher documentEventPublisher) {
        this.storage = storage;
        this.docRepo = docRepo;
        this.docLinkRepo = docLinkRepo;
        this.itemRepo = itemRepo;
        this.orderRepo = orderRepo;
        this.documentEventPublisher = documentEventPublisher;
    }

    @Transactional
    public InitUploadResponse init(UUID linkId, InitUploadRequest req, UUID userId) {
        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing user id");
        }
        if (req.sizeBytes() == null || req.sizeBytes() <= 0 || req.sizeBytes() > MAX_SIZE_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "sizeBytes must be between 1 and " + MAX_SIZE_BYTES);
        }
        LinkType linkType = resolveLinkType(req.linkType());
        DocType docType = req.docType() != null ? req.docType()
                : linkType == LinkType.ORDER ? DocType.ORDER : DocType.ITEM;
        rejectOversizedOrder(docType, req.sizeBytes());
        if (linkType == LinkType.ITEM && !itemRepo.existsById(linkId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Item not found");
        }
        if (linkType == LinkType.ORDER) {
            // A missing order is allowed: new imports use a batch UUID before an order exists.
            orderRepo.findById(linkId).ifPresent(order -> {
                if (!userId.toString().equals(order.getUserId())) {
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not your order");
                }
            });
        }
        storage.ensureBucket();

        UUID docId = UUID.randomUUID();
        Document doc = new Document();
        doc.setDocType(docType);
        doc.setTitle(req.filename());
        doc.setOriginalFilename(req.filename());
        doc.setMimeType(req.contentType());
        doc.setSizeBytes(req.sizeBytes());
        doc.setClassification(Classification.INTERNAL);
        doc.setRevision("A");
        doc.setStatus(Status.DRAFT);
        doc.setBucket(storage.bucket());
        doc.setObjectKey(DocumentStorage.STAGING_PREFIX
                + "%ss/%s/%s".formatted(linkType.name().toLowerCase(), linkId, docId));
        doc.setEncryption(Encryption.NONE);
        doc.setCreatedByUserId(userId);
        doc = docRepo.save(doc);

        DocumentLink link = new DocumentLink();
        link.setLinkId(linkId);
        link.setDocumentId(doc.getId());
        link.setLinkType(linkType);
        link.setPurpose(resolvePurpose(req.purpose()));
        docLinkRepo.save(link);

        String uploadUrl = storage.presignedPutUrl(doc.getBucket(), doc.getObjectKey(), UPLOAD_URL_SECONDS);
        return new InitUploadResponse(doc.getId(), doc.getBucket(), doc.getObjectKey(), uploadUrl,
                OffsetDateTime.now().plusSeconds(UPLOAD_URL_SECONDS));
    }

    @Transactional
    public CompleteUploadResponse complete(UUID linkId, CompleteUploadRequest req, UUID userId, String username) {
        // Locked, so that two simultaneous completions cannot both approve (and seal) an upload.
        Document doc = docRepo.findByIdForUpdate(req.documentId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Document not found"));

        if (!userId.equals(doc.getCreatedByUserId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the uploader can complete this document");
        }
        if (!docLinkRepo.existsByDocumentIdAndLinkId(doc.getId(), linkId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Document is not linked to " + linkId);
        }
        if (doc.getStatus() != Status.DRAFT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Upload already completed");
        }

        String stagingKey = doc.getObjectKey();
        StatObjectResponse stat = storage.stat(doc.getBucket(), stagingKey)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "No object found in storage - upload the file to the presigned URL first"));
        rejectOversizedOrder(doc.getDocType(), stat.size());
        if (doc.getSizeBytes() != null && stat.size() != doc.getSizeBytes()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Size mismatch: declared %d bytes, stored %d bytes".formatted(doc.getSizeBytes(), stat.size()));
        }

        String sealedKey = newSealedKey(stagingKey);
        removeUnusedObjectAfterTransaction(doc.getBucket(), stagingKey, sealedKey);
        doc.setEtag(storage.copyIfUnchanged(doc.getBucket(), stagingKey, stat.etag(), sealedKey));
        doc.setObjectKey(sealedKey);
        doc.setSizeBytes(stat.size());
        doc.setStatus(Status.APPROVED);
        docRepo.save(doc);
        documentEventPublisher.publishUploaded(new DocumentUploadEvent(List.of(doc.getId()), doc.getDocType().name(),
                linkId, null, userId, username));
        return new CompleteUploadResponse(true);
    }

    /** Different for every attempt, so that nothing ever writes to the key of an approved document again. */
    private static String newSealedKey(String stagingKey) {
        String prefix = DocumentStorage.STAGING_PREFIX; // drafts from before it was introduced do not have it
        String path = stagingKey.startsWith(prefix) ? stagingKey.substring(prefix.length()) : stagingKey;
        return SEALED_PREFIX + path + "/" + UUID.randomUUID();
    }

    /** The upload has to survive a rollback, so that the client can complete it again. */
    private void removeUnusedObjectAfterTransaction(String bucket, String stagingKey, String sealedKey) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    storage.remove(bucket, stagingKey);
                } else if (status == STATUS_ROLLED_BACK) {
                    storage.remove(bucket, sealedKey);
                }
            }
        });
    }

    private static void rejectOversizedOrder(DocType docType, long sizeBytes) {
        if (docType == DocType.ORDER && sizeBytes > MAX_ORDER_SIZE_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "ORDER documents must not be larger than " + MAX_ORDER_SIZE_BYTES + " bytes");
        }
    }

    private static LinkType resolveLinkType(String linkType) {
        if (linkType == null || linkType.isBlank()) {
            return LinkType.ITEM;
        }
        try {
            return LinkType.valueOf(linkType.toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "linkType must be ITEM or ORDER");
        }
    }

    private static Purpose resolvePurpose(String purpose) {
        if (purpose == null || purpose.isBlank()) {
            return Purpose.PRIMARY;
        }
        try {
            return Purpose.valueOf(purpose.toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "purpose must be PRIMARY or REFERENCE");
        }
    }
}
