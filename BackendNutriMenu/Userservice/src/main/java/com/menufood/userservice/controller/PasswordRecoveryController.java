package com.menufood.userservice.controller;

import com.menufood.userservice.dto.response.CustomResponse;
import com.menufood.userservice.dto.request.ForgotPasswordRequestDTO;
import com.menufood.userservice.dto.request.VerifyResetPasswordRequestDTO;
import com.menufood.userservice.dto.request.ResetPasswordRequestDTO;
import com.menufood.userservice.dto.response.ForgotPasswordResponseDTO;
import com.menufood.userservice.dto.response.VerifyResetPasswordResponseDTO;
import com.menufood.userservice.service.PasswordRecoveryService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class PasswordRecoveryController {
    private final PasswordRecoveryService recovery;

    @PostMapping("/forgot-password")
    public CustomResponse<ForgotPasswordResponseDTO> forgot(@Valid @RequestBody ForgotPasswordRequestDTO request) {
        return new CustomResponse<>(true, new ForgotPasswordResponseDTO(recovery.start(request.getEmail())),
                "Nếu tài khoản hợp lệ, mã xác minh sẽ được gửi qua email.");
    }

    @PostMapping("/reset-password/verify")
    public CustomResponse<VerifyResetPasswordResponseDTO> verify(@Valid @RequestBody VerifyResetPasswordRequestDTO request) {
        String token = recovery.verify(request.getOtpResetToken(), request.getOtp());
        return new CustomResponse<>(true, new VerifyResetPasswordResponseDTO(token), "Đã xác minh.");
    }

    @PostMapping("/reset-password")
    public CustomResponse<Void> reset(@Valid @RequestBody ResetPasswordRequestDTO request) {
        recovery.reset(request.getResetToken(), request.getNewPassword());
        return new CustomResponse<>(true, null, "Đã đặt lại mật khẩu.");
    }
}
