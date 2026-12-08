-- C: Redis 발급 기록이 DB보다 뒤처졌을 때(데이터 유실 등) DB의 발급 사용자로 다시 채운다.
-- KEYS[1]: 쿠폰별 발급 사용자 Set
-- ARGV[1..]: DB의 발급 사용자
-- 반환: 다시 채운 뒤의 Set 크기
-- 더하기만 한다. 요청한 사용자가 DB에 없으면 그 요청이 스스로 자리를 뺀다(RedisLuaCouponIssuer).
for i = 1, #ARGV do
    redis.call('SADD', KEYS[1], ARGV[i])
end
return redis.call('SCARD', KEYS[1])
