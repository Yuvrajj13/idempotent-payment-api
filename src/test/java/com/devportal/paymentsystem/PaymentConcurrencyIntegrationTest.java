package com.devportal.paymentsystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentConcurrencyIntegrationTest {

	@LocalServerPort
	private int port;

	@Autowired
	private TestRestTemplate restTemplate;

	@Autowired
	private JdbcTemplate jdbcTemplate;

	private final ObjectMapper objectMapper = new ObjectMapper();

	private String baseUrl() {
		return "http://localhost:" + port + "/api";
	}

	private String createSession() throws Exception {
		ResponseEntity<String> response = restTemplate.postForEntity(baseUrl() + "/payment-sessions", null, String.class);
		assertEquals(HttpStatus.OK, response.getStatusCode(), "Expected 200 creating session, body=" + response.getBody());
		JsonNode json = objectMapper.readTree(response.getBody());
		String sessionId = json.get("paymentSessionId").asText();
		assertNotNull(sessionId);
		assertFalse(sessionId.isBlank());
		return sessionId;
	}

	private ResponseEntity<String> sendPayment(String sessionId, String idempotencyKey, BigDecimal amount, String receiver) {
		HttpHeaders headers = new HttpHeaders();
		headers.setContentType(MediaType.APPLICATION_JSON);
		if (idempotencyKey != null) {
			headers.set("Idempotency-Key", idempotencyKey);
		}
		Map<String, Object> body = new HashMap<>();
		body.put("paymentSessionId", sessionId);
		body.put("amount", amount);
		body.put("receiver", receiver);
		HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);
		return restTemplate.postForEntity(baseUrl() + "/payments", entity, String.class);
	}

	private int countPaymentsForSession(String sessionId) {
		Integer count = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM projects.payments WHERE payment_session_id = ?",
				Integer.class, sessionId);
		return count != null ? count : 0;
	}

	@Test
	void test1_sameIdempotencyKey_20ConcurrentRequests_all200SameTransactionIdAndOneRow() throws Exception {
		String sessionId = createSession();
		String idempotencyKey = "idem-same-" + UUID.randomUUID();
		int threads = 20;

		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch ready = new CountDownLatch(threads);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<ResponseEntity<String>>> futures = new ArrayList<>();

		for (int i = 0; i < threads; i++) {
			Callable<ResponseEntity<String>> task = () -> {
				ready.countDown();
				start.await(10, TimeUnit.SECONDS);
				return sendPayment(sessionId, idempotencyKey, new BigDecimal("100.50"), "merchant-1");
			};
			futures.add(pool.submit(task));
		}

		assertTrue(ready.await(10, TimeUnit.SECONDS));
		start.countDown();

		Set<String> txIds = new HashSet<>();
		List<String> failures = new ArrayList<>();
		for (int i = 0; i < threads; i++) {
			ResponseEntity<String> res = futures.get(i).get(30, TimeUnit.SECONDS);
			if (res.getStatusCode() != HttpStatus.OK) {
				failures.add("idx=" + i + " status=" + res.getStatusCodeValue() + " body=" + res.getBody());
				continue;
			}
			JsonNode json = objectMapper.readTree(res.getBody());
			JsonNode txNode = json.get("transactionId");
			if (txNode == null || txNode.isNull() || txNode.asText().isBlank()) {
				failures.add("idx=" + i + " missing transactionId body=" + res.getBody());
				continue;
			}
			txIds.add(txNode.asText());
		}
		pool.shutdownNow();

		int dbRows = countPaymentsForSession(sessionId);
		assertTrue(failures.isEmpty(), "Expected all 20 responses HTTP 200 with transactionId, failures=" + failures);
		assertEquals(1, txIds.size(), "Expected identical transactionId across all 20 responses, got=" + txIds);
		assertEquals(1, dbRows, "Expected exactly 1 row in projects.payments");
	}

	@Test
	void test2_differentIdempotencyKeys_20ConcurrentRequests_oneSuccessRest409AndOneRow() throws Exception {
		String sessionId = createSession();
		int threads = 20;

		ExecutorService pool = Executors.newFixedThreadPool(threads);
		CountDownLatch ready = new CountDownLatch(threads);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<ResponseEntity<String>>> futures = new ArrayList<>();

		for (int i = 0; i < threads; i++) {
			final String key = "idem-diff-" + i + "-" + UUID.randomUUID();
			Callable<ResponseEntity<String>> task = () -> {
				ready.countDown();
				start.await(10, TimeUnit.SECONDS);
				return sendPayment(sessionId, key, new BigDecimal("250.00"), "merchant-2");
			};
			futures.add(pool.submit(task));
		}

		assertTrue(ready.await(10, TimeUnit.SECONDS));
		start.countDown();

		int successCount = 0;
		int conflictCount = 0;
		List<String> unexpected = new ArrayList<>();

		for (int i = 0; i < threads; i++) {
			ResponseEntity<String> res = futures.get(i).get(30, TimeUnit.SECONDS);
			if (res.getStatusCode() == HttpStatus.OK) {
				JsonNode json = objectMapper.readTree(res.getBody());
				JsonNode txNode = json.get("transactionId");
				if (txNode != null && !txNode.isNull() && !txNode.asText().isBlank()) {
					successCount++;
				} else {
					unexpected.add("idx=" + i + " HTTP 200 without transactionId body=" + res.getBody());
				}
			} else if (res.getStatusCode() == HttpStatus.CONFLICT) {
				conflictCount++;
			} else {
				unexpected.add("idx=" + i + " status=" + res.getStatusCodeValue() + " body=" + res.getBody());
			}
		}
		pool.shutdownNow();

		int dbRows = countPaymentsForSession(sessionId);
		assertTrue(unexpected.isEmpty(), "Unexpected responses: " + unexpected);
		assertEquals(1, successCount, "Expected exactly 1 HTTP 200 success");
		assertEquals(threads - 1, conflictCount, "Expected remaining 19 responses to be HTTP 409");
		assertEquals(1, dbRows, "Expected exactly 1 row in projects.payments");
	}

	@Test
	void test3_invalidSession404_completedSessionNewKey409_badInput400() throws Exception {
		ResponseEntity<String> invalidRes = sendPayment("ps-does-not-exist-" + UUID.randomUUID(),
				"idem-" + UUID.randomUUID(), new BigDecimal("10.00"), "merchant-3");
		assertEquals(HttpStatus.NOT_FOUND, invalidRes.getStatusCode(),
				"Expected 404 for invalid session, body=" + invalidRes.getBody());
		JsonNode invalidJson = objectMapper.readTree(invalidRes.getBody());
		assertTrue(invalidJson.hasNonNull("message"));

		String sessionId = createSession();
		ResponseEntity<String> firstRes = sendPayment(sessionId, "idem-first-" + UUID.randomUUID(),
				new BigDecimal("42.00"), "merchant-3");
		assertEquals(HttpStatus.OK, firstRes.getStatusCode(), "First payment should succeed");

		ResponseEntity<String> secondRes = sendPayment(sessionId, "idem-second-" + UUID.randomUUID(),
				new BigDecimal("42.00"), "merchant-3");
		assertEquals(HttpStatus.CONFLICT, secondRes.getStatusCode(),
				"Expected 409 for second payment on COMPLETED session, body=" + secondRes.getBody());
		JsonNode secondJson = objectMapper.readTree(secondRes.getBody());
		assertTrue(secondJson.hasNonNull("message"));

		ResponseEntity<String> missingHeaderRes = sendPayment(sessionId, null, new BigDecimal("42.00"), "merchant-3");
		assertEquals(HttpStatus.BAD_REQUEST, missingHeaderRes.getStatusCode(),
				"Expected 400 for missing Idempotency-Key header, body=" + missingHeaderRes.getBody());
		JsonNode missingHeaderJson = objectMapper.readTree(missingHeaderRes.getBody());
		assertTrue(missingHeaderJson.hasNonNull("message"));

		ResponseEntity<String> badBodyRes = sendPayment(sessionId, "idem-bad-" + UUID.randomUUID(),
				new BigDecimal("-5.00"), "");
		assertEquals(HttpStatus.BAD_REQUEST, badBodyRes.getStatusCode(),
				"Expected 400 for bad request body, body=" + badBodyRes.getBody());
		JsonNode badBodyJson = objectMapper.readTree(badBodyRes.getBody());
		assertTrue(badBodyJson.hasNonNull("message"));
	}
}
