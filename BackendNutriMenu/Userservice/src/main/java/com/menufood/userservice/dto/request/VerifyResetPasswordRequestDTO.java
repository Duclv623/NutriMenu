package com.menufood.userservice.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class VerifyResetPasswordRequestDTO {
    @NotBlank
    @Size(max = 4096)
    private String otpResetToken;

    @NotNull
    @Pattern(regexp = "[0-9]{6}")
    private String otp;
}
