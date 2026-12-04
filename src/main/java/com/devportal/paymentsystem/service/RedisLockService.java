package com.devportal.paymentsystem.service;

import java.util.Collections;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class RedisLockService {

	private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
			"if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
			Long.class);

	@Autowired
	private RedisTemplate<String, String> redisTemplate;

	public boolean acquireLock(String lockKey, String requestId, long timeoutSeconds) {
		Boolean success = redisTemplate.opsForValue().setIfAbsent(lockKey, requestId, timeoutSeconds, TimeUnit.SECONDS);
		return Boolean.TRUE.equals(success);
	}

	public void releaseLock(String lockKey, String requestId) {
		redisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(lockKey), requestId);
	}
}
