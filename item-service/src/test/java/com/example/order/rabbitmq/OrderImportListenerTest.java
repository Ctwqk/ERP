package com.example.order.rabbitmq;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.common.events.DocumentUploadEvent;
import com.example.order.dto.OrderDto;
import com.example.order.service.OrderService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Which import failures go back to RabbitMQ for another attempt. */
class OrderImportListenerTest {

    private final UUID user = UUID.randomUUID();
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final OrderService orders = mock(OrderService.class);
    private final OrderImportListener listener = new OrderImportListener(orders);

    private DocumentUploadEvent event() {
        return new DocumentUploadEvent(List.of(first, second), "ORDER", UUID.randomUUID(), null, user, "u@example.com");
    }

    @ParameterizedTest
    @EnumSource(value = HttpStatus.class, names = {"BAD_REQUEST", "PAYLOAD_TOO_LARGE", "FORBIDDEN", "CONFLICT"})
    void permanentFailureIsAcknowledgedAndDoesNotBlockOtherDocuments(HttpStatus status) {
        OrderDto imported = mock(OrderDto.class);
        when(orders.importOrderFromDocument(first, user.toString())).thenThrow(new ResponseStatusException(status));
        when(orders.importOrderFromDocument(second, user.toString())).thenReturn(imported);

        assertThatCode(() -> listener.onDocumentUploaded(event())).doesNotThrowAnyException();

        verify(orders).importOrderFromDocument(second, user.toString());
    }

    @Test
    void transientFailureIsRetried() {
        when(orders.importOrderFromDocument(first, user.toString()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY));

        assertThatThrownBy(() -> listener.onDocumentUploaded(event())).isInstanceOf(ResponseStatusException.class);
    }
}
