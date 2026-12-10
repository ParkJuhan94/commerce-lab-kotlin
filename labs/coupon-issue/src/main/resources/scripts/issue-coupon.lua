-- C: 1인 1매 확인 → 수량 확인 → 기록을 한 번에 실행한다. Redis는 스크립트를 하나씩 실행하므로 그 사이에 다른 요청이 끼어들 수 없다.
-- KEYS[1]: 쿠폰별 발급 사용자 Set
-- ARGV[1]: userId, ARGV[2]: 총수량
-- 반환: 1 = 발급(기록함), 2 = 이미 발급, 3 = 매진
-- 이미 받은 사용자는 매진 뒤에도 "이미 발급"을 받도록 중복 확인을 먼저 한다(A2와 같은 의미).
if redis.call('SISMEMBER', KEYS[1], ARGV[1]) == 1 then
    return 2
end
if redis.call('SCARD', KEYS[1]) >= tonumber(ARGV[2]) then
    return 3
end
redis.call('SADD', KEYS[1], ARGV[1])
return 1
