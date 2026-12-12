package com.seatwise.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void missingParameterBecomesValidationProblem() {
        ResponseEntity<ProblemDetail> response = handler.badRequest(
                new MissingServletRequestParameterException("slot_start", "string"));
        assertEquals(400, response.getStatusCode().value());
        assertEquals("VALIDATION_FAILED", response.getBody().getProperties().get("code"));
    }

    @Test
    void unknownPathBecomesNotFoundProblem() {
        ResponseEntity<ProblemDetail> response = handler.notFound(
                new NoResourceFoundException(HttpMethod.GET, "/health", "no static resource"));
        assertEquals(404, response.getStatusCode().value());
        assertEquals("NOT_FOUND", response.getBody().getProperties().get("code"));
    }
}
