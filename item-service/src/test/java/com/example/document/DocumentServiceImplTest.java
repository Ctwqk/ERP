package com.example.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.document.domain.Document;
import com.example.document.domain.Document.DocType;
import com.example.document.domain.Document.Status;
import com.example.document.repository.DocumentLinkRepository;
import com.example.document.repository.DocumentRepository;
import com.example.document.service.DocumentServiceImpl;
import com.example.document.service.DocumentStorage;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Who may obtain a download URL. */
@ExtendWith(MockitoExtension.class)
class DocumentServiceImplTest {

    private static final UUID UPLOADER = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();

    @Mock DocumentRepository docs;
    @Mock DocumentLinkRepository links;
    @Mock DocumentStorage storage;

    @InjectMocks DocumentServiceImpl service;

    @BeforeEach
    void setUp() {
        lenient().when(storage.presignedGetUrl(eq("erp-assets"), eq("key"), anyInt())).thenReturn("http://minio/get");
    }

    private UUID document(DocType type, Status status, UUID uploader) {
        Document doc = new Document();
        doc.setId(UUID.randomUUID());
        doc.setDocType(type);
        doc.setStatus(status);
        doc.setBucket("erp-assets");
        doc.setObjectKey("key");
        doc.setCreatedByUserId(uploader);
        when(docs.findById(doc.getId())).thenReturn(Optional.of(doc));
        return doc.getId();
    }

    private void assertDenied(UUID id, UUID caller, HttpStatus expected) {
        assertThatThrownBy(() -> service.downloadUrl(id, caller, false))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(expected));
        verifyNoInteractions(storage);
    }

    @Test
    void uploaderAndAdminCanDownloadAnOrderDocument() {
        UUID id = document(DocType.ORDER, Status.APPROVED, UPLOADER);

        assertThat(service.downloadUrl(id, UPLOADER, false)).isEqualTo("http://minio/get");
        assertThat(service.downloadUrl(id, OTHER, true)).isEqualTo("http://minio/get");
    }

    @Test
    void nobodyElseCanDownloadAnOrderDocument() {
        UUID id = document(DocType.ORDER, Status.APPROVED, UPLOADER);

        assertDenied(id, OTHER, HttpStatus.FORBIDDEN);
        assertDenied(id, null, HttpStatus.FORBIDDEN);
    }

    @Test
    void orderDocumentWithoutUploaderIsNotOpenToCallersWithoutUserId() {
        assertDenied(document(DocType.ORDER, Status.APPROVED, null), null, HttpStatus.FORBIDDEN);
    }

    @Test
    void strangersLearnNothingAboutTheStateOfAnOrderDocument() {
        UUID id = document(DocType.ORDER, Status.DRAFT, UPLOADER);

        assertDenied(id, OTHER, HttpStatus.FORBIDDEN);
        assertDenied(id, UPLOADER, HttpStatus.CONFLICT);
    }

    @Test
    void noUrlForAStoredFileThatIsNotTheApprovedOne() {
        UUID id = document(DocType.ORDER, Status.APPROVED, UPLOADER);
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(storage).verify(any());

        assertThatThrownBy(() -> service.downloadUrl(id, UPLOADER, false)).isInstanceOf(ResponseStatusException.class);
        verify(storage, never()).presignedGetUrl(any(), any(), anyInt());
    }

    @ParameterizedTest
    @EnumSource(value = DocType.class, names = "ORDER", mode = EnumSource.Mode.EXCLUDE)
    void otherDocumentTypesStayShared(DocType type) {
        assertThat(service.downloadUrl(document(type, Status.APPROVED, UPLOADER), OTHER, false))
                .isEqualTo("http://minio/get");
    }
}
