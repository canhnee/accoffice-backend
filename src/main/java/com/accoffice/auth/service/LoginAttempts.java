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
        int accountWait = remainingSeconds(
                "SELECT count(*)::int AS cnt, max(ts) AS latest FROM login_attempts WHERE login_key = ?",
                key, 5);
        int ipWait = remainingSeconds(
                "SELECT count(*)::int AS cnt, max(ts) AS latest FROM login_attempts WHERE ip = ?",
                ip, 8);
        int seconds = Math.max(accountWait, ipWait);
        if (seconds > 0) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUESTS,
                    "Đăng nhập sai quá nhiều lần. Thử lại sau " + formatWait(seconds) + ".");
        }
    }

    private int remainingSeconds(String sql, String value, int threshold) {
        return db.sql(sql).param(value).query((rs, i) -> {
            int count = rs.getInt("cnt");
            if (count < threshold) return 0;
            var latest = rs.getTimestamp("latest");
            if (latest == null) return 0;
            int lockMinutes = lockMinutes(count - threshold);
            return db.sql("SELECT greatest(0, ceil(extract(epoch FROM (?::timestamptz + (? * interval '1 minute') - clock_timestamp())))::int)")
                    .params(latest, lockMinutes)
                    .query(Integer.class)
                    .single();
        }).single();
    }

    static int lockMinutes(int escalationStep) {
        if (escalationStep <= 0) return 5;
        if (escalationStep == 1) return 10;
        return 15;
    }

    static String formatWait(int totalSeconds) {
        int minutes = totalSeconds / 60;
        int seconds = totalSeconds % 60;
        if (minutes <= 0) return seconds + " giây";
        return minutes + " phút " + seconds + " giây";
    }

    void failed(String key, String ip) {
        db.sql("INSERT INTO login_attempts(login_key, ip) VALUES (?, ?)").params(key, ip).update();
    }

    void clear(String key) {
        db.sql("DELETE FROM login_attempts WHERE login_key = ?").param(key).update();
    }
}
