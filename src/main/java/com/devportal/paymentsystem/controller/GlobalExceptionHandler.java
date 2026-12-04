package com.devportal.paymentsystem.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.devportal.paymentsystem.dto.ErrorResponse;
import com.devportal.paymentsystem.exception.BadPaymentRequestException;
import com.devportal.paymentsystem.exception.PaymentConflictException;
import com.devportal.paymentsystem.exception.SessionNotFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

	@ExceptionHandler(SessionNotFoundException.class)
	public ResponseEntity<ErrorResponse> handleNotFound(SessionNotFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResponse(ex.getMessage()));
	}

	@ExceptionHandler(PaymentConflictException.class)
	public ResponseEntity<ErrorResponse> handleConflict(PaymentConflictException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorResponse(ex.getMessage()));
	}

	@ExceptionHandler({ BadPaymentRequestException.class, MissingRequestHeaderException.class,
			HttpMessageNotReadableException.class })
	public ResponseEntity<ErrorResponse> handleBadRequest(Exception ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new ErrorResponse(ex.getMessage()));
	}

}
