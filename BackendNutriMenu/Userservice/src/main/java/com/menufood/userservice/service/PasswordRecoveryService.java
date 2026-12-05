package com.menufood.userservice.service;

import com.menufood.userservice.dao.repository.UserRepository;
import com.menufood.userservice.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import org.springframework.beans.factory.ObjectProvider;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.charset.StandardCharsets;

@Service
@RequiredArgsConstructor
public class PasswordRecoveryService {
    private final com.menufood.userservice.dao.repository.RecoveryAliasRepository aliases;
    private final UserRepository users;
    private final RedisOtpStore otpStore;
    private final RecoveryJwtService recoveryJwt;
    private final PasswordEncoder encoder;
    private final ObjectProvider<JavaMailSender> senders;
    private final SecureRandom random = new SecureRandom();
    @Value("${app.mail.from:${spring.mail.username:no-reply@localhost}}")
    private String from;

    @Transactional
    public String start(String email) {
        JavaMailSender sender = senders.getIfAvailable();
        if (sender == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email service unavailable");
        String challenge = recoveryJwt.issue(RecoveryJwtService.Purpose.VERIFY_OTP);
        Instant now = Instant.now();
        users.findLockedByEmail(email.strip().toLowerCase(Locale.ROOT)).filter(User::isEnabled)
                .ifPresent(user -> {
                    if (user.isRedisOtpPending()
                            && otpStore.reuseDuringCooldown(user.getRecoveryDigest(), digest(challenge))) return;
                    if (user.getRecoveryRequested() != null && user.getOtpHash() != null
                            && user.getRecoveryRequested().isAfter(now.minusSeconds(60))) {
                        aliases.save(new com.menufood.userservice.entity.RecoveryAlias(digest(challenge),
                                user.getRecoveryDigest(), user.getRecoveryExpires()));
                        return;
                    }
                    String otp = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
                    user.setRecoveryDigest(digest(challenge));
                    otpStore.create(user.getRecoveryDigest(), encoder.encode(otp));
                    user.setRedisOtpPending(true);
                    user.setOtpHash(null);
                    user.setRecoveryAttempts(0);
                    user.setRecoveryRequested(now);
                    user.setRecoveryExpires(now.plusSeconds(600));
                    SimpleMailMessage message = new SimpleMailMessage();
                    message.setFrom(from);
                    message.setTo(user.getEmail());
                    message.setSubject("NutriMenu - mã đặt lại mật khẩu");
                    message.setText("Mã xác minh của bạn là " + otp + ". Mã có hiệu lực 10 phút.");
                    sender.send(message);
                });
        aliases.deleteExpired(now);
        return challenge;
    }

    @Transactional(noRollbackFor = ResponseStatusException.class)
    public String verify(String challenge, String otp) {
        recoveryJwt.validate(challenge, RecoveryJwtService.Purpose.VERIFY_OTP);
        String suppliedDigest = digest(challenge);
        String redisDigest = otpStore.resolveAlias(suppliedDigest);
        String challengeDigest = redisDigest != null ? redisDigest : aliases.findById(suppliedDigest)
                .map(com.menufood.userservice.entity.RecoveryAlias::getChallengeDigest).orElse(suppliedDigest);
        User user = lookupDigest(challengeDigest);
        if (user.isRedisOtpPending()) {
            String hash = otpStore.takeAttempt(challengeDigest);
            if (hash == null || !encoder.matches(otp, hash)) throw invalid();
        } else if (user.getOtpHash() == null || user.getRecoveryAttempts() >= 5) {
            throw invalid();
        } else if (!encoder.matches(otp, user.getOtpHash())) {
            user.setRecoveryAttempts(user.getRecoveryAttempts() + 1);
            throw invalid();
        }
        String resetToken = recoveryJwt.issue(RecoveryJwtService.Purpose.RESET_PASSWORD);
        user.setRecoveryDigest(digest(resetToken));
        user.setRedisOtpPending(false);
        user.setOtpHash(null);
        user.setRecoveryExpires(Instant.now().plusSeconds(600));
        return resetToken;
    }

    @Transactional
    public void reset(String token, String password) {
        recoveryJwt.validate(token, RecoveryJwtService.Purpose.RESET_PASSWORD);
        User user = lookupDigest(digest(token));
        if (user.isRedisOtpPending() || user.getOtpHash() != null) throw invalid();
        user.setPasswordHash(encoder.encode(password));
        user.setRecoveryDigest(null);
        user.setRecoveryExpires(null);
    }

    private User lookupDigest(String challengeDigest) {
        return users.findLockedByRecoveryDigest(challengeDigest).filter(User::isEnabled)
                .filter(user -> user.getRecoveryExpires().isAfter(Instant.now()))
                .orElseThrow(this::invalid);
    }

    private ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid or expired verification");
    }

    private String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
