package com.accoffice.auth.service;

import com.accoffice.common.exception.BusinessException;
import com.accoffice.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class LoginAttempts {
    private final JdbcClient db;

    // Serialize requests from the same address even when handled by different app instances.
    void lockIp(String ip) {
        db.sql("SELECT pg_advisory_xact_lock(1, hashtext(?))").param(ip).query((rs, i) -> true).single();
    }

    void check(String key, String ip) {
        db.sql("DELETE FROM login_attempts WHERE ts < now() - interval '24 hours'").update();
        int seconds = db.sql("""
                SELECT coalesce(ceil(extract(epoch FROM max(ts) + interval '15 minutes' - clock_timestamp())), 0)::int
                FROM (
                  (SELECT ts FROM login_attempts WHERE login_key = ? ORDER BY ts DESC LIMIT 1 OFFSET 4)
                  UNION ALL
                  (SELECT ts FROM login_attempts WHERE ip = ? ORDER BY ts DESC LIMIT 1 OFFSET 7)
                ) limits
                """).params(key, ip).query(Integer.class).single();
        if (seconds > 0) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS,
                    "Đăng nhập sai quá nhiều lần. Thử lại sau " + seconds + " giây.");
        }
    }

    void failed(String key, String ip) {
        db.sql("INSERT INTO login_attempts(login_key, ip) VALUES (?, ?)").params(key, ip).update();
    }
}
