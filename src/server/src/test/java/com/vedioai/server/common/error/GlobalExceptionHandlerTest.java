package com.vedioai.server.common.error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.vedioai.server.common.api.ApiErrorResponse;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void returnsStandardInternalErrorForUnexpectedException() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getRequestURI()).thenReturn("/api/test");

        ResponseEntity<ApiErrorResponse> response = handler.unhandled(
                request, new NullPointerException("sensitive internals"));

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("INTERNAL_ERROR", response.getBody().error().code());
        assertEquals("服务器内部错误", response.getBody().error().message());
    }

    @Test
    void rethrowsSpringSecurityAndErrorResponseExceptions() {
        HttpServletRequest request = mock(HttpServletRequest.class);

        assertThrows(AccessDeniedException.class,
                () -> handler.unhandled(request, new AccessDeniedException("denied")));
        assertThrows(ResponseStatusException.class,
                () -> handler.unhandled(request, new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED)));
    }
}
