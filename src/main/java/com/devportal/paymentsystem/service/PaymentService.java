package com.devportal.paymentsystem.service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.devportal.paymentsystem.constants.PaymentStatus;
import com.devportal.paymentsystem.dto.PaymentRequest;
import com.devportal.paymentsystem.dto.PaymentResponse;
import com.devportal.paymentsystem.dto.PaymentSessionResponse;
import com.devportal.paymentsystem.exception.BadPaymentRequestException;
import com.devportal.paymentsystem.exception.PaymentConflictException;
import com.devportal.paymentsystem.model.PaymentSession;
import com.devportal.paymentsystem.repo.PaymentSessionRepository;

@Service
public class PaymentService {

	@Autowired
	private PaymentSessionRepository sessionRepository;

	@Autowired
	private RedisTemplate<String, Object> redisTemplate;

	@Autowired
	private RedisLockService redisLockService;

	@Autowired
	private PaymentTxService paymentTxService;

	@Transactional
	public PaymentSessionResponse createSession() {
		String paymentSessionId = "ps" + UUID.randomUUID();

		PaymentSession session = new PaymentSession();
		session.setPaymentSessionId(paymentSessionId);
		;
		session.setStatus(PaymentStatus.PENDING);
		session.setCreatedAt(LocalDateTime.now());

		sessionRepository.save(session);

		return new PaymentSessionResponse(paymentSessionId);
	}

	public PaymentResponse processPaymentWithLockNPollMech(PaymentRequest request, String idempotencyKey) {
		validatePaymentInput(request, idempotencyKey);

		String sessionId = request.getPaymentSessionId();
		String redisKey = sessionId + ":" + idempotencyKey;
		String lockKey = "LOCK_PAYMENT_" + sessionId;
		String requestId = UUID.randomUUID().toString();

		boolean acquiredLock = redisLockService.acquireLock(lockKey, requestId, 300);
		if (!acquiredLock) {
			PaymentResponse response = waitForTheResponse(redisKey);
			if (response != null) {
				return response;
			}

			throw new PaymentConflictException("Unable to process payment; concurrent request in progress or already handled");
		}

		try {
			// STEP 1 - CHECK REDIS
			PaymentResponse cachedResponse = (PaymentResponse) redisTemplate.opsForValue().get(redisKey);

			if (cachedResponse != null) {
				return cachedResponse;
			}

			// STEP 2-5 - EXECUTE & COMMIT TRANSACTION IN SEPARATE BEAN
			PaymentResponse response = paymentTxService.executePayment(request);

			// STEP 6 - SAVE RESPONSE IN REDIS AFTER COMMIT
			redisTemplate.opsForValue().setIfAbsent(redisKey, response, 10, TimeUnit.MINUTES);

			return response;
		} finally {
			redisLockService.releaseLock(lockKey, requestId);
		}
	}

	private void validatePaymentInput(PaymentRequest request, String idempotencyKey) {
		if (idempotencyKey == null || idempotencyKey.isBlank()) {
			throw new BadPaymentRequestException("Idempotency-Key header must not be blank");
		}
		if (request == null || request.getPaymentSessionId() == null || request.getPaymentSessionId().isBlank()) {
			throw new BadPaymentRequestException("paymentSessionId must not be blank");
		}
		if (request.getReceiver() == null || request.getReceiver().isBlank()) {
			throw new BadPaymentRequestException("receiver must not be blank");
		}
		if (request.getAmount() == null || request.getAmount().compareTo(BigDecimal.ZERO) <= 0) {
			throw new BadPaymentRequestException("amount must be greater than zero");
		}
	}

	private PaymentResponse waitForTheResponse(String redisKey) {
		int retries = 10;
		
		while(retries-- > 0) {
			PaymentResponse response = (PaymentResponse) redisTemplate.opsForValue().get(redisKey);
			
			if(response != null) {
				return response;
			}
			
			try {
				Thread.sleep(1000);
			}catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		
		return null;
	}
	
}
