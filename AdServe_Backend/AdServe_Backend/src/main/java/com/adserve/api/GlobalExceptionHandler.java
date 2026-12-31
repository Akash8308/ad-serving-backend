package com.adserve.api;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.logging.Level;
import java.util.logging.Logger;

/** Renders every failure as RFC 7807 problem+json with a stable "code" property. */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger LOG = Logger.getLogger(GlobalExceptionHandler.class.getName());

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    public ResponseEntity<ProblemDetail> handleMalformedRequest(Exception e) {
        return render(new ApiError(400, "VALIDATION_FAILED", "the request is malformed or has an invalid parameter"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handle(Exception e) {
        // Spring MVC's own errors (404 for unknown paths, 405, 415 ...) already know their status; keep it.
        if (e instanceof ErrorResponse errorResponse) {
            ProblemDetail body = errorResponse.getBody();
            body.setProperty("code", "HTTP_" + errorResponse.getStatusCode().value());
            return ResponseEntity.status(errorResponse.getStatusCode()).headers(errorResponse.getHeaders()).body(body);
        }
        ApiError error = ApiErrorMapper.map(e);
        if (error.status() >= 500) {
            LOG.log(Level.SEVERE, "unhandled error", e);
        }
        return render(error);
    }

    private static ResponseEntity<ProblemDetail> render(ApiError error) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(error.status()), error.message());
        body.setTitle(error.code());
        body.setProperty("code", error.code());
        return ResponseEntity.status(error.status()).body(body);
    }
}
