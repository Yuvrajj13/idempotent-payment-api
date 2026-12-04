package com.devportal.paymentsystem.service;

import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.devportal.paymentsystem.constants.PaymentStatus;
import com.devportal.paymentsystem.dto.PaymentRequest;
import com.devportal.paymentsystem.dto.PaymentResponse;
import com.devportal.paymentsystem.exception.PaymentConflictException;
import com.devportal.paymentsystem.exception.SessionNotFoundException;
import com.devportal.paymentsystem.model.Payment;
import com.devportal.paymentsystem.model.PaymentSession;
import com.devportal.paymentsystem.repo.PaymentRepository;
import com.devportal.paymentsystem.repo.PaymentSessionRepository;

@Service
public class PaymentTxService {

	@Autowired
	private PaymentSessionRepository sessionRepository;

	@Autowired
	private PaymentRepository paymentRepository;

	@Transactional
	public PaymentResponse executePayment(PaymentRequest request) {
		PaymentSession session = sessionRepository.findByPaymentSessionId(request.getPaymentSessionId())
				.orElseThrow(() -> new SessionNotFoundException("Invalid session: " + request.getPaymentSessionId()));

		if (session.getStatus() == PaymentStatus.COMPLETED || session.getStatus() == PaymentStatus.FAILED) {
			throw new PaymentConflictException("Already transaction is " + session.getStatus());
		}

		String transactionId = UUID.randomUUID().toString();

		Payment payment = new Payment();
		payment.setTransactionId(transactionId);
		payment.setReceiver(request.getReceiver());
		payment.setAmount(request.getAmount());
		payment.setPaymentSessionId(request.getPaymentSessionId());

		paymentRepository.save(payment);

		session.setStatus(PaymentStatus.COMPLETED);
		sessionRepository.save(session);

		return new PaymentResponse(transactionId, "Success");
	}

}
