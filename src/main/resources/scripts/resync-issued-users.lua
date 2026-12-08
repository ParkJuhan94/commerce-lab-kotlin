-- C: Redis 발급 기록이 DB보다 뒤처졌을 때(데이터 유실 등) DB의 발급 사용자로 다시 채운다.
-- KEYS[1]: 쿠폰별 발급 사용자 Set
-- ARGV[1]: 이 요청의 userId(DB에 없으면 Set에서 빠진다), ARGV[2..]: DB의 발급 사용자
-- 반환: 다시 채운 뒤의 Set 크기
-- 이 요청의 사용자를 먼저 빼고 DB 사용자를 더하므로, DB에 있는 사용자면 다시 들어간다.
redis.call('SREM', KEYS[1], ARGV[1])
for i = 2, #ARGV do
    redis.call('SADD', KEYS[1], ARGV[i])
end
return redis.call('SCARD', KEYS[1])
