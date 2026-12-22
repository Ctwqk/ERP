package com.example.order.rabbitmq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.common.events.DocumentUploadEvent;
import com.example.document.domain.Document;
import com.example.document.repository.DocumentLinkRepository;
import com.example.document.repository.DocumentRepository;
import com.example.document.service.DocumentStorage;
import com.example.order.integration.InventoryClient;
import com.example.order.integration.ItemLookup;
import com.example.order.repository.OrderRepository;
import com.example.order.service.OrderServiceImpl;
import com.example.order.service.CurrentUserProvider;
import com.example.order.utils.XlsxFixtures;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Which import failures go back to RabbitMQ for another attempt. Uses the real import service and spreadsheet reader;
 * only storage and repositories are replaced.
 */
class OrderImportListenerTest {

    private final UUID user = UUID.randomUUID();
    private final OrderRepository orders = mock(OrderRepository.class);
    private final DocumentRepository documents = mock(DocumentRepository.class);
    private final DocumentStorage storage = mock(DocumentStorage.class);
    private final OrderServiceImpl service = new OrderServiceImpl(orders, mock(DocumentLinkRepository.class), documents,
            storage, mock(ItemLookup.class), mock(InventoryClient.class), mock(CurrentUserProvider.class), true);
    private final OrderImportListener listener = new OrderImportListener(service);
    private UUID first;
    private UUID second;

    @BeforeEach
    void setUp() {
        first = document("first");
        second = document("second");
    }

    private UUID document(String objectKey) {
        Document doc = new Document();
        doc.setId(UUID.randomUUID());
        doc.setDocType(Document.DocType.ORDER);
        doc.setCreatedByUserId(user);
        doc.setOriginalFilename("po.xlsx");
        doc.setStatus(Document.Status.APPROVED);
        doc.setBucket("b");
        doc.setObjectKey(objectKey);
        when(documents.findByIdForUpdate(doc.getId())).thenReturn(Optional.of(doc));
        return doc.getId();
    }

    private void stored(String objectKey, byte[] file) {
        when(storage.open("b", objectKey)).thenAnswer(inv -> new ByteArrayInputStream(file));
    }

    private DocumentUploadEvent event() {
        return new DocumentUploadEvent(List.of(first, second), "ORDER", UUID.randomUUID(), null, user, "u@example.com");
    }

    static Stream<Arguments> invalidSpreadsheets() {
        return Stream.of(
                Arguments.of("more than 5000 rows", XlsxFixtures.withOrderLines(5_001)),
                Arguments.of("more than 5000 rows", XlsxFixtures.withOrderLinesButNoHeader(5_001)),
                Arguments.of("malformed XML", XlsxFixtures.replacePart(XlsxFixtures.orderBySku(),
                        "[Content_Types].xml", "<Types>")),
                Arguments.of("larger than 1048576 bytes", new byte[2 * 1024 * 1024]),
                Arguments.of("Expected a 32-bit integer", XlsxFixtures.orderBySku(new Object[] {"BOLT", 1.5, 25})));
    }

    @ParameterizedTest
    @MethodSource("invalidSpreadsheets")
    void spreadsheetThatFailsValidationIsA4xxAndNotRetried(String reason, byte[] file) {
        stored("first", file);
        stored("second", file);

        assertThatThrownBy(() -> service.importOrderFromDocument(first, user.toString()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).contains(reason);
                });

        // Returning normally acknowledges the message; the listener container only retries after an exception.
        assertThatCode(() -> listener.onDocumentUploaded(event())).doesNotThrowAnyException();

        verify(storage, times(2)).open("b", "first"); // the direct call above and one delivery
        verify(storage).open("b", "second"); // the failure does not keep other documents from being processed
        verify(orders, never()).save(any());
    }

    @Test
    void transientFailureIsRetried() {
        when(storage.open("b", "first")).thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY));

        assertThatThrownBy(() -> listener.onDocumentUploaded(event())).isInstanceOf(ResponseStatusException.class);

        verify(storage, never()).open("b", "second");
    }
}
