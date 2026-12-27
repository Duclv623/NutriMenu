package com.menufood.userservice.dto.response;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public class VerifyResetPasswordResponseDTO {
    private final String resetToken;
}
