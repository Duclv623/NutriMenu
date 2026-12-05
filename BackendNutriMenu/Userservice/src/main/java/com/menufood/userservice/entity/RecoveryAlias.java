package com.menufood.userservice.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;

@Entity
@Table(name = "recovery_alias")
@Getter
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RecoveryAlias {
    @Id
    @Column(length = 64)
    private String aliasDigest;
    @Column(nullable = false, length = 64)
    private String challengeDigest;
    private Instant expiresAt;
}
